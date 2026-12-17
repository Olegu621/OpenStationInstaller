package dev.openstation.installer.core;

import static dev.openstation.installer.core.InstallObserver.*;
import java.util.*;
import java.io.IOException;

public final class ObserverTest {
    static final class FakeStation implements Clock,Evidence {
        long now; int fails, reads, tails;
        boolean brokenTail,offline;
        List<String> calls=new ArrayList<>();
        Queue<Snapshot> q=new ArrayDeque<>();
        public long millis(){return now;}
        public void sleep(long duration){if(duration!=3000)throw new AssertionError("interval");now+=duration;}
        public Snapshot read(Phase phase)throws IOException{
            if(++reads>425)throw new AssertionError("poll limit");
            calls.add(phase.name());
            if(offline || fails-->0)throw new IOException("lost");
            return q.poll();
        }
        public String tail(Phase phase,int lines)throws IOException{
            tails++;calls.add("tail"+lines);
            if(brokenTail)throw new IOException();
            StringBuilder b=new StringBuilder();for(int i=1;i<=50;i++)b.append(i).append('\n');
            return b.toString();
        }
    }
    static Snapshot s(Integer one,String boot,boolean up,Integer two,boolean marker){
        return new Snapshot("new",one,boot,up,two,marker);
    }
    static Report run(FakeStation f)throws Exception{return new InstallObserver("new","a").await(f,f);}
    static FakeStation good(){
        FakeStation f=new FakeStation();
        f.q.add(s(0,"a",true,null,false));
        f.q.add(s(null,"b",true,null,false));
        f.q.add(s(null,"b",true,0,true));
        return f;
    }
    static void check(String name,boolean ok){
        if(!ok)throw new AssertionError(name);
        System.out.println("PASS "+name);
    }
    public static void main(String[] args)throws Exception{
        FakeStation f=new FakeStation(); f.q.add(s(1,"a",true,null,false));
        Report r=run(f);
        check("rc1",r.result==Phase.FAILED && r.at==Phase.FIRST && r.note.startsWith("rc=1\n11\n") && r.note.endsWith("\n50") && f.calls.toString().equals("[FIRST, tail40]"));
        f=good();f.fails=3;r=run(f);
        check("disconnects",r.result==Phase.DONE && r.disconnects==3 && f.now==9000);
        f=new FakeStation();f.offline=true;r=run(f);
        check("timeout",r.result==Phase.FAILED&&r.note.equals("timeout")&&f.now==1200000&&f.reads==400);
        f=new FakeStation();
        f.q.add(new Snapshot("stale",99,"a",true,null,false));
        f.q.add(s(0,"a",true,null,false));
        f.q.add(s(null,"a",true,null,false));
        f.q.add(s(null,"b",false,null,false));
        f.q.add(s(null,"b",true,null,false));
        f.q.add(s(null,"b",true,0,true));
        r=run(f);
        check("sequence",r.result==Phase.DONE&&f.calls.toString().equals("[FIRST, FIRST, REBOOT, REBOOT, REBOOT, SECOND]"));
        f=new FakeStation();
        f.q.add(s(0,"a",true,null,false));f.q.add(s(null,"b",true,null,false));f.q.add(s(null,"b",true,0,false));
        check("marker",run(f).result==Phase.FAILED);
        f=new FakeStation();f.brokenTail=true;f.q.add(s(4,"a",true,null,false));r=run(f);
        check("tailIO",r.result==Phase.FAILED && f.tails==1 && f.reads==1 && r.note.contains("rc=4"));
    }
}