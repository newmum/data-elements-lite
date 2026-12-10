package com.linewell.dataelement.platform.scheduling;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.ssssssss.magicapi.core.annotation.MagicModule;
import org.ssssssss.script.annotation.Comment;
import com.linewell.dataelement.shared.error.ErrorDetailSanitizer;

/** Original task audit/state adapter, restricted to the three retained native collectors. */
@Component
@MagicModule("systemJobs")
public class MagicJobModule {
    private static final Set<String> JOBS=Set.of("leafy-bulletins","leafy-latency","leafy-provenance");
    private final JdbcTemplate jdbc;
    private final Map<String,Map<String,Object>> states=new ConcurrentHashMap<>();
    public MagicJobModule(JdbcTemplate jdbc){this.jdbc=jdbc;}
    @Comment("执行所选监控任务回调并记录单库审计，同任务串行")
    public String run(String job,Supplier<String> action){
        if(job==null||!JOBS.contains(job))throw new IllegalArgumentException("Unknown Magic task: "+job);
        synchronized(state(job)){return runAudited(job,action);}
    }
    private String runAudited(String job,Supplier<String> action){
        Objects.requireNonNull(action,"action");long started=System.nanoTime();
        jdbc.update("""
            INSERT INTO api_job_t(tid,job_code,run_count,last_started_at,last_status,last_error)
            VALUES(?,?,1,?,'RUNNING',NULL)
            ON DUPLICATE KEY UPDATE run_count=run_count+1,last_started_at=VALUES(last_started_at),last_status='RUNNING',last_error=NULL
            """,UUID.randomUUID().toString().replace("-",""),job,LocalDateTime.now());
        try{
            String result=action.get();finish(job,started,"disabled".equals(result)?"DISABLED":"partial".equals(result)?"PARTIAL":"COMPLETED",null);return result;
        }catch(RuntimeException failure){
            String detail=failure.getMessage()==null?failure.getClass().getSimpleName():ErrorDetailSanitizer.errorText(failure.getMessage());finish(job,started,"FAILED",detail);throw failure;
        }
    }
    @Comment("取得所选任务在当前进程内的状态，热刷新保留")
    public Map<String,Object> state(String job){
        if(job==null||!JOBS.contains(job))throw new IllegalArgumentException("Unknown Magic task: "+job);
        return states.computeIfAbsent(job,ignored->new ConcurrentHashMap<>());
    }
    private void finish(String job,long started,String status,String error){
        jdbc.update("UPDATE api_job_t SET last_finished_at=?,last_duration_ms=?,last_status=?,last_error=? WHERE job_code=?",
            LocalDateTime.now(),(System.nanoTime()-started)/1_000_000L,status,error==null?null:error.substring(0,Math.min(error.length(),1024)),job);
    }
}
