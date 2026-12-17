package dev.openstation.installer;

import android.content.Context;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.view.*;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import java.text.SimpleDateFormat;
import java.util.*;

public final class ReviewScreen extends FrameLayout {
    public interface Listener {void onStart(String ip);}
    private static final int SKY=0xff70ecdf, WHITE=0xfff1f5ff, MUTED=0xffb3c2db, PANEL=0xff111e34;
    private final LinearLayout page;
    private final ScrollView scroller;
    private final Orb anim;
    private final EditText ip;
    private final Button start;
    private final ProgressBar bar;
    private final TextView title, summary, log, meter, label;
    private int dp(float v){return Math.round(v*getResources().getDisplayMetrics().density);}
    private GradientDrawable box(int c,int edge){
        GradientDrawable d=new GradientDrawable();d.setColor(c);d.setCornerRadius(dp(18));d.setStroke(dp(1),edge);return d;
    }
    private TextView text(String s,int size,int fg,boolean bold){
        TextView t=new TextView(getContext());t.setText(s);t.setTextColor(fg);t.setTextSize(size);
        t.setTypeface(Typeface.create("sans-serif",bold?Typeface.BOLD:Typeface.NORMAL));
        return t;
    }
    private void row(View child,int gap,int height){
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,height<0?-2:dp(height));
        lp.topMargin=dp(gap);page.addView(child,lp);
    }
    public ReviewScreen(Context ctx,Listener listener){
        super(ctx);
        setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,new int[]{0xff142748,0xff080e1d,0xff10132a}));
        page=new LinearLayout(ctx);page.setOrientation(LinearLayout.VERTICAL);page.setPadding(dp(22),dp(24),dp(22),dp(26));
        scroller=new ScrollView(ctx);scroller.addView(page,new ScrollView.LayoutParams(-1,-2));
        addView(scroller,new FrameLayout.LayoutParams(Math.min(getResources().getDisplayMetrics().widthPixels,dp(565)),-1,Gravity.CENTER_HORIZONTAL));
        row(text("OPENSTATION    /    MAX     ·     2.0.3",13,SKY,true),4,-1);
        title=text("Установка",32,WHITE,true);row(title,14,-1);
        summary=text("Демонстрация интерфейса. Подключения к колонке нет.",15,MUTED,false);row(summary,5,-1);
        label=text("IP-адрес станции",15,WHITE,true);row(label,21,-1);
        ip=new EditText(ctx);ip.setSingleLine(true);ip.setHint("192.168.1.25");ip.setTextSize(18);ip.setHintTextColor(0xff91a3c4);
        ip.setInputType(InputType.TYPE_CLASS_PHONE);ip.setTextColor(WHITE);ip.setPadding(dp(16),0,dp(16),0);
        ip.setBackground(box(PANEL,0xff364e72));ip.setId(View.generateViewId());label.setLabelFor(ip.getId());row(ip,8,56);
        start=new Button(ctx);start.setText("Установить OpenStation");start.setAllCaps(false);start.setTextSize(16);start.setTextColor(0xff071833);
        start.setTypeface(Typeface.DEFAULT_BOLD);start.setBackground(box(SKY,SKY));row(start,13,56);
        meter=text("Ожидание запуска",15,MUTED,true);row(meter,18,-1);
        bar=new ProgressBar(ctx,null,android.R.attr.progressBarStyleHorizontal);bar.setMax(100);
        bar.setProgressTintList(android.content.res.ColorStateList.valueOf(SKY));row(bar,4,12);
        row(text("Журнал",18,WHITE,true),17,-1);
        log=text("События появятся после запуска демо.",13,0xffc7d8f6,false);
        log.setTypeface(Typeface.MONOSPACE);log.setLineSpacing(dp(4),1);log.setMinLines(3);
        log.setPadding(dp(14),dp(14),dp(14),dp(14));log.setBackground(box(PANEL,0xff253858));row(log,8,-1);
        start.setOnClickListener(v->{
            String host=ip.getText().toString().trim();
            if(!valid(host)){ip.setError("Нужен IPv4 из четырёх чисел от 0 до 255");return;}
            ((InputMethodManager)ctx.getSystemService(Context.INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(ip.getWindowToken(),0);
            listener.onStart(host);
        });
        anim=new Orb(ctx);addView(anim,new LayoutParams(-1,-1));scroller.setVisibility(GONE);
    }
    static boolean valid(String host){
        String[] parts=host.split("\\.",-1);if(parts.length!=4)return false;
        for(String part:parts)if(!part.matches("0|[1-9][0-9]{0,2}")||Integer.parseInt(part)>255)return false;
        return !parts[0].equals("0")&&Integer.parseInt(parts[0])<224;
    }
    void splash(float p){anim.t=p;anim.invalidate();}
    public void form(){anim.setVisibility(GONE);scroller.setVisibility(VISIBLE);}
    public void begin(){form();title.setText("Ход установки");log.setText("");start.setVisibility(GONE);ip.setEnabled(false);}
    public void progress(int value,String message){
        bar.setProgress(value);meter.setText(value+"%    "+message);
        String time=new SimpleDateFormat("HH:mm:ss",Locale.ROOT).format(new Date());
        log.append((log.length()==0?"":"\n")+time+"  "+message);
        if(value<100)scroller.post(()->scroller.scrollTo(0,page.getHeight()));
    }
    public void done(){
        form();ip.setVisibility(GONE);label.setVisibility(GONE);title.setText("Готово");title.setTextColor(SKY);
        summary.setText("Демонстрация завершена. На станции ничего не изменилось.");
        scroller.post(()->scroller.scrollTo(0,0));
    }
    void save(Bundle b){
        b.putString("ip",ip.getText().toString());b.putString("events",log.getText().toString());
        b.putCharSequence("meter",meter.getText());b.putInt("percent",bar.getProgress());
    }
    void restore(Bundle b){
        ip.setText(b.getString("ip"));if(b.getLong("start")>0)begin();
        log.setText(b.getString("events"));bar.setProgress(b.getInt("percent"));meter.setText(b.getCharSequence("meter"));
    }
    final class Orb extends View {
        float t;final Paint brush=new Paint(Paint.ANTI_ALIAS_FLAG);
        Orb(Context c){super(c);setContentDescription("Запуск OpenStation, 10 секунд");}
        @Override public void onDraw(Canvas c){
            float x=getWidth()/2f,y=getHeight()*.38f,r=Math.min(dp(76),Math.min(x*.5f,y*.58f));
            brush.setShader(new RadialGradient(x,y,1.9f*r,new int[]{0x8853dfff,0x552f72ca,0x000b1a3b},null,Shader.TileMode.CLAMP));
            c.drawCircle(x,y,1.9f*r,brush);brush.setShader(null);
            for(int i=0;i<36;i++){
                double a=(i/36.0+t)*Math.PI*2;
                float k=(float)(.6+.4*Math.cos(a-t*10*Math.PI));
                brush.setColor(Color.HSVToColor(new float[]{175+i*2.7f,.63f,.55f+.45f*k}));
                c.drawCircle(x+(float)Math.cos(a)*r,y+(float)Math.sin(a)*r,r*(.038f+.043f*k),brush);
            }
            brush.setTextAlign(Paint.Align.CENTER);brush.setColor(WHITE);brush.setTextSize(dp(26));brush.setTypeface(Typeface.DEFAULT_BOLD);
            c.drawText("OpenStation",x,y+r+dp(47),brush);
            brush.setColor(SKY);brush.setTextSize(dp(12));c.drawText("MAX    /    2.0.3     ·     ДЕМО",x,y+r+dp(72),brush);
            brush.setColor(0xff304768);c.drawRoundRect(x-r,y+r+dp(94),x+r,y+r+dp(97),4,4,brush);
            brush.setColor(SKY);c.drawRoundRect(x-r,y+r+dp(94),x-r+2*r*t,y+r+dp(97),4,4,brush);
        }
    }
}