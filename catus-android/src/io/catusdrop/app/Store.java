package io.catusdrop.app;

import android.content.*;
import android.database.Cursor;
import android.database.sqlite.*;
import java.io.File;
import java.util.*;

final class Store extends SQLiteOpenHelper {
    static final String MAC = "mac";
    static final String NEW="new", UPLOAD="upload", CHECK="check", RETRY="retry", DONE="done", SOURCE="source";
    static final long PAUSED=Long.MAX_VALUE;
    static final class Row {
        String id=UUID.randomUUID().toString(), uri="", name="文件", captured="", hash="", remote="", state=NEW, status="", title="", message="";
        long due=0, created=System.currentTimeMillis();
        int attempts;
        // Version 1 could queue videos only.
        String sourceType="video";
        File file(Context c) { return new File(c.getNoBackupFilesDir(),id+".m4a"); }
        boolean paused(){ return due==PAUSED && !DONE.equals(state); }
        void ready(){ due=0; attempts=0; message=""; }
        void pause(String msg){ due=PAUSED; message=msg; }
        void delay(String msg){
            due=System.currentTimeMillis()+Math.min(900000L,15000L << Math.min(attempts++,6));
            message=msg;
        }
    }
    private static Store instance;
    static synchronized Store get(Context c){
        if(instance==null) instance=new Store(c.getApplicationContext());
        return instance;
    }
    private Store(Context c){ super(c,"tasks.db",null,2); setWriteAheadLoggingEnabled(true); }
    public void onCreate(SQLiteDatabase db){
        db.execSQL("CREATE TABLE tasks (id TEXT PRIMARY KEY,uri TEXT,name TEXT,captured TEXT,hash TEXT,remote TEXT,state TEXT,status TEXT,title TEXT,message TEXT,due INTEGER,created INTEGER,attempts INTEGER,source_type TEXT NOT NULL DEFAULT 'video')");
        db.execSQL("CREATE INDEX by_due ON tasks(due)");
        db.execSQL("CREATE UNIQUE INDEX by_hash ON tasks(hash) WHERE hash<>''");
    }
    public void onUpgrade(SQLiteDatabase db,int oldVersion,int newVersion){
        if(oldVersion<2) db.execSQL("ALTER TABLE tasks ADD COLUMN source_type TEXT NOT NULL DEFAULT 'video'");
    }
    void save(Row r){
        ContentValues v=new ContentValues();
        v.put("id",r.id); v.put("uri",r.uri); v.put("name",r.name); v.put("captured",r.captured);
        v.put("hash",r.hash); v.put("remote",r.remote); v.put("state",r.state); v.put("status",r.status);
        v.put("title",r.title); v.put("message",r.message); v.put("due",r.due); v.put("created",r.created); v.put("attempts",r.attempts); v.put("source_type",r.sourceType);
        SQLiteDatabase db=getWritableDatabase();
        if(db.update("tasks",v,"id=?",new String[]{r.id})==0) db.insertOrThrow("tasks",null,v);
    }
    List<Row> select(String clause,String... args){
        List<Row> list=new ArrayList<>();
        try(Cursor c=getReadableDatabase().rawQuery("SELECT * FROM tasks "+clause,args)){
            while(c.moveToNext()){
                Row r=new Row();
                r.id=c.getString(0); r.uri=c.getString(1); r.name=c.getString(2); r.captured=c.getString(3);
                r.hash=c.getString(4); r.remote=c.getString(5); r.state=c.getString(6); r.status=c.getString(7);
                r.title=c.getString(8); r.message=c.getString(9); r.due=c.getLong(10); r.created=c.getLong(11); r.attempts=c.getInt(12); r.sourceType=c.getString(13);
                list.add(r);
            }
        }
        return list;
    }
    Row first(String clause,String... args){
        List<Row> list=select(clause+" LIMIT 1",args);
        return list.isEmpty()?null:list.get(0);
    }
    void remove(Row row){ getWritableDatabase().delete("tasks","id=?",new String[]{row.id}); }
    void enqueue(List<String> uris, boolean mac){
        SQLiteDatabase db=getWritableDatabase();
        db.beginTransaction();
        try{
            for(String uri:uris){
                Row r=first("WHERE uri=? AND (source_type='mac')=?+0 AND state IN ('new','mac','source') ORDER BY created DESC",uri,mac?"1":"0");
                if(r==null) r=new Row();
                r.uri=uri;
                if(mac) r.sourceType=MAC;
                r.state=mac ? MAC : NEW;
                r.ready();
                save(r);
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }
}
