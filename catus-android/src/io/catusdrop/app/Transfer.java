package io.catusdrop.app;

import android.app.*;
import android.content.*;
import android.os.*;
import java.util.*;

public final class Transfer extends Service {
    private static final String CHANNEL="transfers";
    private static final int ID=7;
    private PowerManager.WakeLock lock;
    private volatile boolean alive=true;
    private long last;
    private NotificationManager notifications;

    static void start(Context c,String retry){
        Intent intent=new Intent(c,Transfer.class);
        if(retry!=null) intent.putExtra("retry",retry);
        c.startForegroundService(intent);
    }
    public IBinder onBind(Intent intent){ return null; }
    public void onCreate(){
        super.onCreate();
        notifications=getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL,"转写进度",NotificationManager.IMPORTANCE_LOW));
        lock=getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Catus:share");
        lock.setReferenceCounted(false);
    }
    public int onStartCommand(Intent intent,int flags,int startId){
        long accepted=SystemClock.elapsedRealtime();
        boolean mac=intent.getBooleanExtra("mac",false);
        startForeground(ID,notification(mac?"准备发送到 Mac":"正在准备任务",-1));
        lock.acquire(30*60*1000L);
        List<String> uris=new ArrayList<>();
        ClipData clip=intent.getClipData();
        if(clip!=null) for(int i=0;i<clip.getItemCount();i++) uris.add(clip.getItemAt(i).getUri().toString());
        String retry=intent.getStringExtra("retry");
        Engine.worker.execute(()->{
            try{
                Store db=Store.get(this);
                db.enqueue(uris,mac);
                Engine.wake(db,this,retry);
                if(db.first("WHERE due<?",String.valueOf(Store.PAUSED))!=null){
                    Engine.schedule(this,Engine.RECOVERY,90000);
                    if(mac && SystemClock.elapsedRealtime()-accepted<15000 && intent.getBooleanExtra("direct",false) && (flags & (START_FLAG_REDELIVERY | START_FLAG_RETRY))==0)
                        Direct.batch(this,db,uris,()->alive);
                    Engine.run(this,()->alive,this,0);
                }
            } catch(RuntimeException error){
                Engine.toast(this,getString(R.string.interrupted, getString(R.string.app_name)));
            } finally {
                Engine.main.post(()->stopSelfResult(startId));
            }
        });
        return START_REDELIVER_INTENT;
    }
    private Notification notification(String msg,int value){
        PendingIntent open=PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class),PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this,CHANNEL).setSmallIcon(R.drawable.sound).setContentTitle(getString(R.string.app_name))
            .setContentText(msg).setContentIntent(open).setOnlyAlertOnce(true).setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setProgress(100,Math.max(0,value),value<0).build();
    }
    void progress(Store.Row r,int value){
        long now=SystemClock.elapsedRealtime();
        if(now-last<600) return;
        last=now;
        if(!lock.isHeld()) lock.acquire(30*60*1000L);
        String msg=Store.NEW.equals(r.state)?"正在准备音频":Store.UPLOAD.equals(r.state)?"正在上传音频":"正在更新进度";
        if(Store.MAC.equals(r.state)) msg="正在发到 Mac";
        notifications.notify(ID,notification(msg+(value<0?"":"  "+value+"%"),value));
    }
    public void onTimeout(int startId,int type){ alive=false; stopSelf(); }
    public void onDestroy(){
        alive=false;
        if(lock.isHeld()) lock.release();
        super.onDestroy();
    }
}
