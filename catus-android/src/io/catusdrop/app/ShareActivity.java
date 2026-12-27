package io.catusdrop.app;

import android.app.Activity;
import android.content.*;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;
import java.util.*;

public class ShareActivity extends Activity {
    protected boolean sendToMac(){ return false; }
    protected void onCreate(Bundle saved){
        super.onCreate(saved);
        if(!(this instanceof DirectShareActivity)) forward();
    }
    protected boolean direct(){return false;}
    protected final void forward(){
        try {
            Intent in=getIntent();
            LinkedHashSet<Uri> items=new LinkedHashSet<>();
            String type=Intent.normalizeMimeType(in.getType());
            boolean mixed = Intent.ACTION_SEND_MULTIPLE.equals(in.getAction()) && "*/*".equals(type);
            if(type==null || !(type.startsWith("video/") || (sendToMac() ?
                    type.startsWith("image/") || mixed : type.startsWith("audio/")))){
                toast(sendToMac() ? "请选择图片或视频" : "请选择录音或视频"); return;
            }
            try {
                if(Intent.ACTION_SEND.equals(in.getAction())) add(items,in.getParcelableExtra(Intent.EXTRA_STREAM));
                else if(Intent.ACTION_SEND_MULTIPLE.equals(in.getAction())){
                    ArrayList<?> all=in.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                    if(all!=null) for(Object u:all) add(items,u);
                } else return;
            } catch(android.os.BadParcelableException ignored){}
            ClipData clip=in.getClipData();
            if(clip!=null) for(int i=0;i<clip.getItemCount();i++) add(items,clip.getItemAt(i).getUri());
            int total=items.size();
            items.removeIf(u->checkUriPermission(u,android.os.Process.myPid(),android.os.Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION)!=android.content.pm.PackageManager.PERMISSION_GRANTED);
            if(items.isEmpty()){ toast("无法读取文件，请在原应用重新分享"); return; }
            ClipData grant=null;
            for(Uri u:items){
                if(grant==null) grant=new ClipData(getString(R.string.app_name),new String[]{type},new ClipData.Item(u));
                else grant.addItem(new ClipData.Item(u));
                if((in.getFlags() & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)!=0){
                    try { getContentResolver().takePersistableUriPermission(u,Intent.FLAG_GRANT_READ_URI_PERMISSION); }
                    catch(SecurityException ignored){}
                }
            }
            Intent service=new Intent(this,Transfer.class);
            service.putExtra("mac",sendToMac());
            service.putExtra("direct",direct());
            service.setClipData(grant);
            service.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startForegroundService(service);
            String unit=mixed?" 个文件":type.startsWith("image/")?" 张图片":type.startsWith("audio/")?" 条录音":" 个视频";
            toast(items.size()+unit+(sendToMac()?"已加入 Mac 传输队列":"已加入转写队列")+(total>items.size()?"，其余文件未获授权":""));
        } catch(RuntimeException e){ toast("无法接收，请解锁后重新分享文件"); }
        finally { finish(); }
    }
    void add(Set<Uri> items,Object obj){
        if(obj instanceof Uri && "content".equals(((Uri)obj).getScheme())) items.add((Uri)obj);
    }
    void toast(String msg){ Toast.makeText(this,msg,Toast.LENGTH_SHORT).show(); }
}
