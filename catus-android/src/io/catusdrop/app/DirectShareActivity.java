package io.catusdrop.app;

import android.os.Build;
import android.os.Bundle;
import android.content.pm.PackageManager;

public final class DirectShareActivity extends ShareActivity {
    private static final String NEARBY="android.permission.NEARBY_WIFI_DEVICES";
    private boolean direct;
    @Override protected boolean sendToMac(){ return true; }
    @Override protected boolean direct(){ return direct; }
    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        requesting = saved != null && saved.getBoolean("requesting");
        if (requesting) return;
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(NEARBY) != PackageManager.PERMISSION_GRANTED) {
                requesting = true;
                requestPermissions(new String[]{NEARBY}, 42);
                return;
            }
            direct = true;
        }
        forward();
    }
    private boolean requesting;
    @Override protected void onSaveInstanceState(Bundle out){
        out.putBoolean("requesting",requesting); super.onSaveInstanceState(out);
    }
    @Override public void onRequestPermissionsResult(int id,String[] p,int[] grants){
        if(id!=42) return;
        requesting=false;
        direct=grants.length>0 && grants[0]==PackageManager.PERMISSION_GRANTED;
        if(!direct) toast("未授权附近设备，改用普通 Wi-Fi");
        forward();
    }
}
