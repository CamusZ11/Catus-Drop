package io.catusdrop.app;

import android.app.job.*;
import android.content.*;
import android.net.*;
import android.os.*;
import android.widget.Toast;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import static io.catusdrop.app.Store.*;

/** One writer for new shares, foreground transfers, user retries and scheduled jobs. */
final class Engine {
    static final ExecutorService worker=Executors.newSingleThreadExecutor();
    static final Handler main=new Handler(Looper.getMainLooper());
    static volatile String activeId="";
    static volatile int percent=-1;
    static final int RECOVERY=101, NEXT=102;
    static void schedule(Context c,int id,long delay){
        JobInfo job=new JobInfo.Builder(id,new ComponentName(c,ResumeJob.class))
            .setPersisted(true).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setMinimumLatency(Math.max(0,delay)).setBackoffCriteria(30000,JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            .build();
        if(c.getSystemService(JobScheduler.class).schedule(job)!=JobScheduler.RESULT_SUCCESS)
            throw new IllegalStateException("无法安排重试");
    }
    static boolean online(Context c){
        ConnectivityManager cm=c.getSystemService(ConnectivityManager.class);
        NetworkCapabilities cap=cm.getNetworkCapabilities(cm.getActiveNetwork());
        return cap!=null && cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }
    // Recover files left between a crash and the final database/cache update.
    private static boolean cleaned;
    static void clean(Context c,Store db){
        if(cleaned) return;
        File[] files=c.getNoBackupFilesDir().listFiles();
        if(files==null) return;
        for(File f:files){
            String name=f.getName();
            if(name.startsWith("catus-audio-") && name.endsWith(".m4a")) f.delete();
            else if(name.matches("[0-9a-f-]{36}[.]m4a")){
                Row owner=db.first("WHERE id=?",name.substring(0,36));
                if(owner==null || DONE.equals(owner.state)) f.delete();
            }
        }
        cleaned=true;
    }
    static void wake(Store db,Context c,String retry){
        boolean paired=Api.paired(c);
        for(Row r:db.select("WHERE due=? AND state NOT IN ('done','source')",String.valueOf(PAUSED))){
            if("*".equals(retry) || r.id.equals(retry) || (paired && "请先配对服务器".equals(r.message))){
                r.ready(); db.save(r);
            }
        }
    }
    static void run(Context c,BooleanSupplier alive,Transfer fg,int jobId){
        Store db=Store.get(c);
        clean(c,db);
        while(alive.getAsBoolean()){
            long now=System.currentTimeMillis();
            Row r=db.first("WHERE due<=? ORDER BY (state='new') DESC,due,created,rowid",String.valueOf(now));
            if(r==null) break;
            if(!NEW.equals(r.state) && !MAC.equals(r.state) && !online(c)){
                db.getWritableDatabase().execSQL("UPDATE tasks SET message='等待网络连接',due=? WHERE due<=? AND state NOT IN ('new','mac')",new Object[]{now+15000,now});
                continue;
            }
            activeId=r.id; percent=-1;
            IntConsumer progress=value->{
                if(!alive.getAsBoolean()) throw new CancellationException();
                percent=value;
                if(fg!=null) fg.progress(r,value);
            };
            try{
                progress.accept(-1);
                if(MAC.equals(r.state)) MacUpload.send(c,db,r,progress);
                else if(NEW.equals(r.state)) extract(c,db,r,progress);
                else {
                    if(UPLOAD.equals(r.state) && !r.file(c).isFile()){
                        r.state=SOURCE; r.pause("音频已丢失，请从原应用重新分享");
                    } else {
                        try { Api.execute(c,r,progress); }
                        catch(IOException e){ r.delay("连接中断，稍后自动重试"); }
                    }
                    db.save(r);
                    if(DONE.equals(r.state)) r.file(c).delete();
                }
            } catch(CancellationException stopped){ break; }
            finally { activeId=""; percent=-1; }
        }
        Row next=db.first("WHERE due<? ORDER BY due",String.valueOf(PAUSED));
        if(next!=null && alive.getAsBoolean()){
            schedule(c,jobId==RECOVERY?NEXT:RECOVERY,next.due-System.currentTimeMillis());
        }
    }
    private static void extract(Context c,Store db,Row r,IntConsumer progress){
        Uri uri=Uri.parse(r.uri);
        try{
            Audio.extract(c,r,progress);
        } catch(CancellationException e){ throw e; }
        catch(Exception e){
            r.file(c).delete(); r.state=SOURCE; r.hash="";
            r.pause(e instanceof Audio.Problem ? e.getMessage() : "文件读取中断，请从原应用重新分享");
            db.save(r); return;
        } finally {
            try{ c.getContentResolver().releasePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION); }
            catch(SecurityException ignored){}
        }
        Row previous=db.first("WHERE hash=? AND id!=?",r.hash,r.id);
        if(previous!=null){
            if(SOURCE.equals(previous.state) || (UPLOAD.equals(previous.state) && !previous.file(c).exists())){
                if(!r.file(c).renameTo(previous.file(c))){
                    r.hash=""; r.state=SOURCE; r.pause("空间不足，请清理后重新分享"); db.save(r); return;
                }
                previous.state=UPLOAD; previous.ready(); db.save(previous);
            }
            r.file(c).delete(); db.remove(r);
            if(previous.paused()) toast(c,c.getString(R.string.duplicate, c.getString(R.string.app_name)));
            else if(DONE.equals(previous.state)) toast(c,"这份文件已转写");
            return;
        }
        r.state=UPLOAD; r.ready(); db.save(r);
    }
    static void toast(Context c,String msg){
        main.post(()->Toast.makeText(c,msg,Toast.LENGTH_SHORT).show());
    }
}
