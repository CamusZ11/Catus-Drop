package io.catusdrop.app;

import android.app.job.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.*;

public final class ResumeJob extends JobService {
    private final Map<Integer,AtomicBoolean> running=new HashMap<>();
    public boolean onStartJob(JobParameters params){
        int id=params.getJobId();
        AtomicBoolean alive=new AtomicBoolean(true);
        running.put(id,alive);
        Engine.worker.execute(()->{
            boolean retry=false;
            try { Engine.run(this,alive::get,null,id); }
            catch(RuntimeException ignored){ retry=true; }
            boolean failed=retry;
            Engine.main.post(()->{
                if(running.remove(id,alive)) jobFinished(params,failed);
            });
        });
        return true;
    }
    public boolean onStopJob(JobParameters params){
        AtomicBoolean alive=running.remove(params.getJobId());
        if(alive!=null) alive.set(false);
        return true;
    }
}
