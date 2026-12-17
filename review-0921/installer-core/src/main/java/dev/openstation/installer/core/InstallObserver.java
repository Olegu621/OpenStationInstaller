package dev.openstation.installer.core;

import java.io.IOException;
import java.util.Objects;

/** Passive observer. All evidence belongs to a single run. No shell, networking or credentials. */
public final class InstallObserver {
    public enum Phase { FIRST, REBOOT, SECOND, DONE, FAILED }
    public static final long POLL_MS = 3000, FIRST_MS = 1200000, BOOT_MS = 300000, SECOND_MS = 900000;
    public interface Clock {
        long millis();
        void sleep(long duration) throws InterruptedException;
    }
    public interface Evidence {
        Snapshot read(Phase phase) throws IOException;
        String tail(Phase phase, int maxLines) throws IOException;
    }
    public static final class Snapshot {
        public final String run, bootId;
        public final Integer first, second;
        public final boolean completed, marker;
        public Snapshot(String run, Integer first, String bootId, boolean completed, Integer second, boolean marker) {
            this.run=run; this.first=first; this.bootId=bootId; this.completed=completed;
            this.second=second; this.marker=marker;
        }
    }
    public static final class Report {
        public final Phase result, at;
        public final String note;
        public final int disconnects;
        private Report(Phase result,Phase at,String note,int disconnects){
            this.result=result; this.at=at; this.note=note; this.disconnects=disconnects;
        }
    }
    private final String run, initialBoot;
    public InstallObserver(String run,String boot){
        if(run==null || run.trim().isEmpty() || boot==null || boot.trim().isEmpty())
            throw new IllegalArgumentException("run and initial boot ID required");
        this.run=run; initialBoot=boot;
    }
    private static long budget(Phase p) {
        return p==Phase.FIRST? FIRST_MS : p==Phase.REBOOT? BOOT_MS : SECOND_MS;
    }
    public Report await(Evidence source,Clock clock) throws InterruptedException {
        Objects.requireNonNull(source);
        Phase phase=Phase.FIRST;
        long started=clock.millis();
        String boot=null;
        int lost=0;
        for(;;){
            long remaining=budget(phase)-(clock.millis()-started);
            if(remaining<=0) return new Report(Phase.FAILED,phase,"timeout",lost);
            if(Thread.interrupted()) throw new InterruptedException();
            Snapshot s=null;
            try {s=source.read(phase);} catch(IOException transport){lost++;}
            remaining=budget(phase)-(clock.millis()-started);
            if(remaining<=0) return new Report(Phase.FAILED,phase,"timeout",lost);
            if(s==null || !run.equals(s.run)){clock.sleep(Math.min(POLL_MS,remaining));continue;}
            if(phase==Phase.REBOOT){
                if(s.bootId!=null && !s.bootId.trim().isEmpty() && !initialBoot.equals(s.bootId) && s.completed){
                    boot=s.bootId; phase=Phase.SECOND; started=clock.millis();continue;
                }
            } else {
                if(phase==Phase.SECOND && !boot.equals(s.bootId))
                    return new Report(Phase.FAILED,phase,"unexpected boot",lost);
                Integer rc=phase==Phase.FIRST?s.first:s.second;
                if(rc!=null && rc!=0){
                    String tail;
                    try {tail=last40(source.tail(phase,40));}
                    catch(IOException unavailable){tail="log unavailable";}
                    return new Report(Phase.FAILED,phase,"rc="+rc+"\n"+tail,lost);
                }
                if(rc!=null){
                    if(phase==Phase.SECOND){
                        if(!s.marker) return new Report(Phase.FAILED,phase,"missing PHASE2_DONE",lost);
                        return new Report(Phase.DONE,phase,"PHASE2_DONE",lost);
                    }
                    phase=Phase.REBOOT;started=clock.millis();continue;
                }
            }
            clock.sleep(Math.min(POLL_MS,remaining));
        }
    }
    static String last40(String input){
        if(input==null)return "";
        String[] lines=input.split("\\r?\\n");
        StringBuilder b=new StringBuilder();
        for(int i=Math.max(0,lines.length-40);i<lines.length;i++){
            if(b.length()>0)b.append('\n');
            b.append(lines[i]);
        }
        return b.toString();
    }
}