package dev.openstation.installer;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

/** No permissions or real device actions. Demo clock only. */
public final class ReviewActivity extends Activity {
    private final Handler h=new Handler(Looper.getMainLooper());
    private ReviewScreen screen;
    private long opened,started;
    private int step;
    private static final String[] EVENTS={"Проверка адреса", "Проверка версии", "Подготовка файлов",
        "Фаза 1", "Ожидание перезагрузки", "Загрузка системы", "Фаза 2", "Проверка результата", "Готово"};
    @Override public void onCreate(Bundle b){
        super.onCreate(b);
        opened=b==null?SystemClock.elapsedRealtime():b.getLong("opened");
        started=b==null?0:b.getLong("start");
        step=b==null?0:b.getInt("step");
        screen=new ReviewScreen(this,ip->{
            started=SystemClock.elapsedRealtime();
            step=0;
            screen.begin();
            advance();
        });
        setContentView(screen);
        if(b!=null)screen.restore(b);
        if(started>0)advance();else splash();
    }
    private void splash(){
        long t=SystemClock.elapsedRealtime()-opened;
        if(t>=10000){screen.form();return;}
        screen.splash(t/10000f);h.postDelayed(this::splash,32);
    }
    private void advance(){
        int upto=(int)Math.min(EVENTS.length-1,(SystemClock.elapsedRealtime()-started)/1200);
        while(step<=upto){
            screen.progress(step*100/(EVENTS.length-1),EVENTS[step]);step++;
        }
        if(step==EVENTS.length)screen.done();
        else h.postDelayed(this::advance,120);
    }
    @Override protected void onSaveInstanceState(Bundle b){
        super.onSaveInstanceState(b);b.putLong("opened",opened);b.putLong("start",started);b.putInt("step",step);screen.save(b);
    }
    @Override public void onDestroy(){h.removeCallbacksAndMessages(null);super.onDestroy();}
}