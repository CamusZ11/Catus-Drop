package io.catusdrop.app;

import android.net.Network;
import android.net.wifi.p2p.*;
import android.os.Looper;
import android.os.SystemClock;
import java.io.*;
import java.net.*;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import javax.net.ssl.SSLSocket;
import org.json.JSONObject;

/** A single explicitly requested, non-persistent group for this batch only. */
final class Direct implements AutoCloseable {
    private final WifiP2pManager manager;
    private final WifiP2pManager.Channel channel;
    private final String name="DIRECT-CT-"+UUID.randomUUID().toString().substring(0,8);
    private final String pass=UUID.randomUUID().toString().replace("-","");
    private ServerSocket listener;
    private boolean requested;
    private volatile boolean closed;

    private Direct(Transfer service) {
        manager=service.getSystemService(WifiP2pManager.class);
        channel=Objects.requireNonNull(manager.initialize(service,Looper.getMainLooper(),null));
    }

    static void batch(Transfer service,Store db,List<String> uris,BooleanSupplier alive) {
        List<Store.Row> rows=new ArrayList<>();
        for(String uri:new LinkedHashSet<>(uris)){
            Store.Row row=db.first("WHERE uri=? AND state='mac' ORDER BY created DESC",uri);
            if(row!=null) rows.add(row);
        }
        if(rows.isEmpty() || !alive.getAsBoolean()) return;
        try(Direct direct=new Direct(service)){
            direct.start(service,rows.size());
            for(Store.Row r:rows){
                if(!alive.getAsBoolean()) return;
                Engine.activeId=r.id;
                Engine.percent=-1;
                MacUpload.send(service,db,r,value->{
                    if(!alive.getAsBoolean()) throw new CancellationException();
                    Engine.percent=value;
                    service.progress(r,value);
                },direct);
                if(!Store.DONE.equals(r.state)){
                    if(Store.MAC.equals(r.state) && !r.paused()){ r.ready(); db.save(r); }
                    throw new IOException("Use LAN");
                }
            }
        } catch(Exception e) {
            if(alive.getAsBoolean()) Engine.toast(service,"直连不可用，剩余文件将通过普通 Wi-Fi 发送");
        } finally { Engine.activeId=""; Engine.percent=-1; }
    }

    private WifiP2pGroup group() throws Exception {
        CompletableFuture<WifiP2pGroup> wait=new CompletableFuture<>();
        manager.requestGroupInfo(channel,wait::complete);
        return wait.get(2,TimeUnit.SECONDS);
    }
    private void start(Transfer service,int count) throws Exception {
        Network network=MacUpload.wifiNetwork(service);
        if(network==null || group()!=null) throw new IOException("Wi-Fi busy");
        JSONObject settings=new JSONObject(new String(Files.readAllBytes(
            new File(service.getFilesDir(),"mac.json").toPath()),"UTF-8"));
        WifiP2pConfig config=new WifiP2pConfig.Builder().setNetworkName(name)
            .setPassphrase(pass).setGroupOperatingFrequency(5180).build();
        CompletableFuture<Boolean> created=new CompletableFuture<>();
        manager.createGroup(channel,config,new WifiP2pManager.ActionListener(){
            public void onSuccess(){if(closed) manager.removeGroup(channel,null); created.complete(true);}
            public void onFailure(int reason){created.complete(false);}
        });
        if(!created.get(5,TimeUnit.SECONDS)) throw new IOException("No Wi-Fi Direct");
        requested=true;
        long deadline=SystemClock.elapsedRealtime()+6500;
        while(SystemClock.elapsedRealtime()<deadline){
            WifiP2pGroup g=group();
            if(g!=null && g.isGroupOwner() && name.equals(g.getNetworkName())){
                CompletableFuture<WifiP2pInfo> info=new CompletableFuture<>();
                manager.requestConnectionInfo(channel,info::complete);
                InetAddress a=info.get(2,TimeUnit.SECONDS).groupOwnerAddress;
                if(a!=null && "192.168.49.1".equals(a.getHostAddress())){
                    listener=new ServerSocket(0,2,a);
                    listener.setSoTimeout(22000);
                    try(SSLSocket control=MacUpload.connect(network,settings)){
                        byte[] body=new JSONObject().put("token",settings.getString("token"))
                            .put("direct",1).put("ssid",name).put("password",pass)
                            .put("port",listener.getLocalPort()).put("count",count).toString().getBytes("UTF-8");
                        DataOutputStream out=new DataOutputStream(control.getOutputStream());
                        out.writeInt(body.length);out.write(body);out.flush();
                        control.setSoTimeout(6000);
                        if(!MacUpload.read(new DataInputStream(control.getInputStream())).optBoolean("ready"))
                            throw new IOException("Mac unavailable");
                    }
                    return;
                }
            }
            Thread.sleep(150);
        }
        throw new IOException("No direct address");
    }
    SSLSocket accept(JSONObject settings) throws IOException,java.security.GeneralSecurityException,org.json.JSONException {
        Socket plain=listener.accept();
        try {
            plain.setSendBufferSize(2097152);
            plain.setSoTimeout(8000);
            return MacUpload.secure(plain,settings);
        } catch(Exception e){plain.close();throw e;}
    }
    @Override public void close(){
        closed=true;
        try {
            if(listener!=null) listener.close();
            if(requested){
                WifiP2pGroup g=group();
                if(g==null || name.equals(g.getNetworkName())){
                    CountDownLatch done=new CountDownLatch(1);
                    manager.removeGroup(channel,new WifiP2pManager.ActionListener(){
                        public void onSuccess(){done.countDown();}
                        public void onFailure(int reason){done.countDown();}
                    });
                    done.await(2,TimeUnit.SECONDS);
                }
            }
        } catch(Exception ignored){} finally {channel.close();}
    }
}
