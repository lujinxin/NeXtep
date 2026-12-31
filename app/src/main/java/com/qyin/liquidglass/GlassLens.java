/* Copyright (c) 2026 Qyin24 | SPDX-License-Identifier: MIT */
package com.qyin.liquidglass;

import android.graphics.*;
import android.os.Build;
import static java.lang.Math.*;

/** One reusable painter per surface. All coordinates are local pixels. */
public final class GlassLens {
    public static final int BUTTON=0, BASE=1, PILL=2, THUMB=3, PANEL=4;
    /** Paint a known background in the component's local coordinates, excluding the glass itself. */
    public interface Backdrop { void draw(Canvas local); }
    /** A source patch in canvas pixels. Published images are never redrawn in place. */
    public static final class Atlas {
        final Bitmap sharp,frosted;
        final Matrix textureToCanvas;
        final boolean transparentOutside;

        public Atlas(Bitmap sharp,Bitmap frosted,float left,float top){
            this.sharp=sharp;this.frosted=frosted;
            textureToCanvas=new Matrix();
            textureToCanvas.setTranslate(left,top);
            transparentOutside=false;
        }

        public Atlas(Bitmap sharp,Bitmap frosted,Matrix textureToCanvas){
            this.sharp=sharp;this.frosted=frosted;
            this.textureToCanvas=new Matrix(textureToCanvas);
            transparentOutside=true;
        }
    }
    /** One producer and many visible lenses. UI thread only. Pass a stable drawing
     * of the current background, never a screenshot of the rendered hierarchy. */
    public static final class LiveBackdrop implements Backdrop, AutoCloseable {
        private final android.os.Handler main=new android.os.Handler(android.os.Looper.getMainLooper());
        private final java.util.Set<Runnable> observers=new java.util.LinkedHashSet<>();
        private final long limit;
        private long latest=-1;
        private Backdrop source;
        private boolean frozen,closed,scheduled;
        private final Runnable expire=()->{
            scheduled=false;
            if(source!=null&&!frozen){
                if(available())schedule();else{source=null;notifyChange();}
            }
        };
        public LiveBackdrop(){this(200);}
        public LiveBackdrop(long maxAgeMillis){
            if(maxAgeMillis<16||maxAgeMillis>60000)throw new IllegalArgumentException("maxAgeMillis");
            limit=maxAgeMillis;
        }
        private long age(){return android.os.SystemClock.uptimeMillis()-latest;}
        private void schedule(){
            if(!scheduled&&!frozen&&source!=null&&!observers.isEmpty()){
                scheduled=true;main.postDelayed(expire,Math.max(1,limit-age()));
            }
        }
        private void stop(){main.removeCallbacks(expire);scheduled=false;}
        private void notifyChange(){for(Runnable r:observers)r.run();}
        public void observe(Runnable listener){if(!closed){observers.add(listener);schedule();}}
        public void forget(Runnable listener){observers.remove(listener);if(observers.isEmpty())stop();}
        public int observerCount(){return observers.size();}
        public boolean available(){return source!=null&&(frozen||age()<limit);}
        /** timestamp is the producer frame time in SystemClock.uptimeMillis units. */
        public boolean publish(long timestamp,Backdrop next){
            long now=android.os.SystemClock.uptimeMillis();
            if(closed||next==null||next==this||timestamp<latest||timestamp>now||now-timestamp>=limit)return false;
            latest=timestamp;source=next;frozen=false;schedule();notifyChange();return true;
        }
        public void pause(){if(available()){frozen=true;stop();notifyChange();}}
        public void unavailable(){stop();source=null;latest=android.os.SystemClock.uptimeMillis();notifyChange();}
        @Override public void close(){closed=true;unavailable();observers.clear();}
        @Override public void draw(Canvas c){if(available())source.draw(c);}
    }
    private final GlassStyle resolved=new GlassStyle();
    private final GlassStyle.Governor budget=new GlassStyle.Governor();
    private final float[] corners=new float[4],radii=new float[8];
    private GlassStyle parent;
    private long frameNanos;
    /** One frame timestamp across every view in a window. */
    public void frameTime(long value){frameNanos=value;}
    void shareWith(GlassLens child){
        child.parent=parent;child.frameNanos=frameNanos;child.budget.refreshRate=budget.refreshRate;
    }
    private Path clip;
    public void parent(GlassStyle outer){parent=outer;}
    /** A custom path is supplied in host pixels. It retains layered light, without edge sampling. */
    public void clip(Path outline){clip=outline;}
    public void refreshRate(float hz){if(hz>=24&&hz<=240)budget.refreshRate=hz;}
    public GlassStyle.Quality effectiveQuality(){return resolved.quality;}
    private void prepare(GlassStyle raw,int kind,float a){
        resolved.set(raw);
        resolved.clarity=max(0,min(1,raw.clarity));
        resolved.smoothing=max(0,min(1,raw.smoothing));
        if(raw.quality==GlassStyle.Quality.AUTO){
            GlassStyle.Governor governor=raw.governor;
            if(governor==null && parent!=null)governor=parent.governor;
            if(governor==null)governor=budget;
            governor.frame(frameNanos>0?frameNanos:System.nanoTime());
            resolved.quality=governor.tier();
            if(a>.08f&&kind!=PANEL&&kind!=BASE&&resolved.quality==GlassStyle.Quality.LIGHT)
                resolved.quality=GlassStyle.Quality.STANDARD;
        }
        if(kind==PANEL&&raw.material<0)resolved.material=.82f;
        if(parent!=null&&raw.nesting!=GlassStyle.Nesting.THROUGH){
            float mix=raw.nesting==GlassStyle.Nesting.INHERIT?1:1-a;
            resolved.material=(resolved.material<0?.1f:resolved.material)*(1-mix)
                    +mix*(parent.material<0?.82f:parent.material);
            resolved.frost=raw.frost*(1-mix)+parent.frost*mix;
            // Keep reading panels and explicit inheritance intact. Ease only the decorative coat.
            if(raw.nesting==GlassStyle.Nesting.BLEND && kind!=PANEL)
                resolved.opacity*=1-.22f*mix*max(0,min(1,parent.opacity))*(1-max(0,min(1,parent.clarity)));
        }
    }
    private void shape(float w,float h,float sx,float sy,int kind,GlassStyle style,float density){
        path.reset();
        if(clip!=null){path.set(clip);return;}
        // NeXtep extension to Qyin 3.0.1 (original Git blob 75b2be5f6b6b). Keep BASE radius
        // support on upgrades so the 10dp media card and capsule selector can share a material.
        boolean custom=(kind==PANEL||kind==BUTTON||kind==BASE)&&style.corners!=null;
        for(int i=0;i<4;i++)corners[i]=custom?style.corners[i]*density:
            (kind==PANEL?24*density:min(w,h)/2);
        float factor=min(1,min(w/max(1,max(corners[0]+corners[1],corners[2]+corners[3])),
                                h/max(1,max(corners[0]+corners[3],corners[1]+corners[2]))));
        for(int i=0;i<4;i++){
            corners[i]*=factor;
            radii[2*i]=corners[i]*sx;
            radii[2*i+1]=corners[i]*sy;
        }
        float largest=max(max(corners[0],corners[1]),max(corners[2],corners[3]));
        float s=style.smoothing*=max(0,min(1,5*(1-2*largest/min(w,h))));
        if(s==0){path.addRoundRect(bounds,radii,Path.Direction.CW);return;}
        for(int i=0;i<4;i++){
            float r=corners[i],x=i==0||i==3?bounds.left+r*sx:bounds.right-r*sx;
            float y=i<2?bounds.top+r*sy:bounds.bottom-r*sy;
            for(int j=0;j<=20;j++){
                double angle=PI*(1+i*.5+j*.025),dx=cos(angle),dy=sin(angle);
                double length=r/(1-s+s*sqrt(sqrt(dx*dx*dx*dx+dy*dy*dy*dy)));
                float px=x+(float)(sx*length*dx),py=y+(float)(sy*length*dy);
                if(i==0&&j==0)path.moveTo(px,py);else path.lineTo(px,py);
            }
        }
        path.close();
    }
    private final RectF bounds=new RectF(),inner=new RectF(),sample=new RectF();
    private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
    private final Path path=new Path();
    private float[] vertices;
    private final float[] meshCorners=new float[4];
    private int meshX,meshY;
    private float meshU,meshV,meshW,meshH,meshRim,meshGain,meshZoom,meshSmooth;
    private Bitmap bitmap,filtered,small;
    private Canvas input,output,mini;
    private GlassShader runtime;
    private boolean shaderFailed;
    private String pathUsed="layered";
    public String renderer(){return pathUsed;}
    public void release(){bitmap=filtered=small=null;input=output=mini=null;runtime=null;vertices=null;}
    private void patch(int w,int h,int divisor){
        int sw=max(1,w/divisor),sh=max(1,h/divisor);
        if(bitmap==null||bitmap.getWidth()!=w||bitmap.getHeight()!=h){
            bitmap=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);
            filtered=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);
            input=new Canvas(bitmap);output=new Canvas(filtered);
        }
        if(small==null||small.getWidth()!=sw||small.getHeight()!=sh){
            small=Bitmap.createBitmap(sw,sh,Bitmap.Config.ARGB_8888);
            mini=new Canvas(small);
        }
    }
    private void project(Canvas c,float cx,float cy,float width,float height,float radius,float power,float d,int kind,GlassStyle style){
        // Deform a local patch along the capsule normal, keeping the center registered.
        p.setShader(null);p.setStyle(Paint.Style.FILL);p.setColor(Color.WHITE);
        float u=bitmap.getWidth()/2f,v=bitmap.getHeight()/2f;
        float cell=d*(style.quality==GlassStyle.Quality.STANDARD?5.5f:3.5f);
        int nx=max(12,min(120,(int)ceil(2*u/cell))),ny=max(12,min(80,(int)ceil(2*v/cell)));
        int count=(nx+1)*(ny+1)*2;
        float hw=width/2,hh=height/2;
        float rim=max(.01f,min(radius, min((kind==PANEL?15:22)*d,radius*.65f)*max(0,style.thickness)));
        float gain=.52f*max(0,min(2,style.refraction))*min(1,max(0,style.thickness));
        rim*=1-.36f*style.clarity;
        gain*=1-.2f*style.clarity;
        float zoom=kind==THUMB?1+.56f*power:1;
        // Keep coordinates local. A scrolling panel can reuse its mesh when only the source moved.
        if(vertices==null||meshX!=nx||meshY!=ny||meshU!=u||meshV!=v||meshW!=hw||meshH!=hh||
           meshRim!=rim||meshGain!=gain||meshZoom!=zoom||meshSmooth!=style.smoothing||!java.util.Arrays.equals(meshCorners,corners)){
            meshX=nx;meshY=ny;meshU=u;meshV=v;meshW=hw;meshH=hh;
            meshRim=rim;meshGain=gain;meshZoom=zoom;meshSmooth=style.smoothing;
            System.arraycopy(corners,0,meshCorners,0,4);
            if(vertices==null||vertices.length<count)vertices=new float[count];
            int n=0;
            for(int j=0;j<=ny;j++){
                float y=(2*v*j/ny-v)*zoom;

                for(int i=0;i<=nx;i++){
                    float x=2*u*i/nx-u;
                    float rad=min(radius,corners[y<0?(x<0?0:1):(x<0?3:2)]);
                    float ax=hw-rad,ay=hh-rad;
                    float dx=x-max(-ax,min(ax,x)),dy=y-max(-ay,min(ay,y));
                    float length=(float)sqrt(dx*dx+dy*dy);
                    float distance=rad-length;
                    if(meshSmooth>0&&length>.01f){
                        float n4=(float)sqrt(sqrt(dx*dx*dx*dx+dy*dy*dy*dy));
                        distance=rad-(length+(n4-length)*meshSmooth);
                        float k=meshSmooth/(n4*n4*n4);
                        dx=(1-meshSmooth)*dx/length+k*dx*dx*dx;
                        dy=(1-meshSmooth)*dy/length+k*dy*dy*dy;
                        length=(float)sqrt(dx*dx+dy*dy);
                    }
                    if(length<.01f){
                        if(hw-abs(x)<hh-abs(y)){dx=signum(x);distance=hw-abs(x);}
                        else{dy=signum(y);distance=hh-abs(y);}
                        length=1;
                    }
                    float f=max(0,min(1,1-distance/rim));
                    float k=gain*f*f*(3-2*f)*rim/max(length,.01f);
                    vertices[n++]=x+dx*k;vertices[n++]=y+dy*k;
                }
            }
        }
        float mix=style.material<0?(kind==THUMB||style.frost<.4f?0:1):
                min(1,(style.material+.045f*(1-style.material)*(1-style.clarity))*style.frost);
        if(kind==THUMB)mix*=.55f-.53f*power;
        // Both layers have identical geometry. Blend them once before projecting.
        if(mix>0&&mix<1){
            p.setAlpha(round(255*mix));
            input.drawBitmap(filtered,0,0,p);p.setAlpha(255);
        }
        int save=c.save();
        try{
            c.translate(cx,cy);
            c.drawBitmapMesh(mix>=1?filtered:bitmap,nx,ny,vertices,0,null,0,p);
        }finally{c.restoreToCount(save);}
        pathUsed="canvas";
    }
    /** Passive light follows a pointer. Do not start a press or capture touches. */
    public void glint(Canvas canvas,float x,float y,float d,float intensity){
        if(!resolved.glint||resolved.reduced()||intensity<=0||path.isEmpty())return;
        int save=canvas.save();
        try{
            canvas.clipPath(path);
            p.setStyle(Paint.Style.FILL);p.setColor(Color.WHITE);
            p.setShader(new RadialGradient(x,y,94*d,0x26ffffff,0x00ffffff,Shader.TileMode.CLAMP));
            p.setAlpha(round(255*min(1,intensity*resolved.shine)));
            canvas.drawPaint(p);
        }finally{p.setShader(null);canvas.restoreToCount(save);}
    }
    private float guard;
    private long lastSample;
    private void protect(Canvas c,GlassStyle style,float density,boolean sampled){
        RectF z=style.readZone;
        if(z==null)return;
        float w=bounds.width(),h=bounds.height();
        inner.set(bounds.left+z.left*w,bounds.top+z.top*h,bounds.left+z.right*w,bounds.top+z.bottom*h);
        long time=System.nanoTime();
        if(!sampled){guard=.62f;lastSample=0;}
        else if(lastSample==0||time-lastSample>=150000000L){
            lastSample=time;
            float lo=1,hi=0;
            for(int i=0;i<5;i++)for(int j=0;j<3;j++){
                int x=(int)(bitmap.getWidth()/2f+inner.left+(i+.5f)*inner.width()/5-bounds.centerX());
                int y=(int)(bitmap.getHeight()/2f+inner.top+(j+.5f)*inner.height()/3-bounds.centerY());
                int rgb=bitmap.getPixel(max(0,min(bitmap.getWidth()-1,x)),max(0,min(bitmap.getHeight()-1,y)));
                float l=(.213f*Color.red(rgb)+.715f*Color.green(rgb)+.072f*Color.blue(rgb))/255;
                lo=min(lo,l);hi=max(hi,l);
            }
            float risk=(style.darkInk()?1-lo:hi)+.22f*(hi-lo);
            float next=max(.08f,min(.68f,(risk-.33f)*1.12f));
            if(abs(guard-next)>.045f)guard=max(next,guard-.12f);
        }
        p.setShader(null);p.setStyle(Paint.Style.FILL);
        p.setColor(style.darkInk()?Color.WHITE:Color.BLACK);
        // Feather behind the label with a few local strokes, no offscreen blur.
        int alpha=round(255*(1-(float)pow(1-guard,.25)));
        p.setAlpha(alpha);
        for(int i=0;i<4;i++){
            c.drawRoundRect(inner,10*density,10*density,p);inner.inset(-density,-density);
        }
    }
    /** Render moving lenses from one published patch. searchFlow is zero for regular shapes. */
    public boolean drawSampled(Canvas c,float cx,float cy,float width,float height,float sx,float sy,
                               float power,float lx,float ly,float pulse,int kind,GlassStyle style,float density,
                               Atlas atlas,float searchFlow){
        if(atlas==null||!c.isHardwareAccelerated()||Build.VERSION.SDK_INT<33||shaderFailed)return false;
        float w=width*sx,h=height*sy;
        if(w<1||h<1)return false;
        prepare(style,kind,power);
        if(resolved.quality==GlassStyle.Quality.STANDARD||resolved.quality==GlassStyle.Quality.LIGHT)return false;
        bounds.set(cx-w/2,cy-h/2,cx+w/2,cy+h/2);
        if(searchFlow==0)shape(width,height,sx,sy,kind,resolved,density);
        int state=c.save();
        try{
            if(runtime==null)runtime=new GlassShader();
            p.setColor(Color.WHITE);p.setStyle(Paint.Style.FILL);
            p.setShader(runtime.bind(atlas.sharp,atlas.frosted,cx,cy,w,h,density,sx,sy,
                    power,lx,ly,pulse,kind,resolved,corners,searchFlow,atlas.textureToCanvas,atlas.transparentOutside));
            // The connected search control has a fixed vertical envelope in both states.
            float verticalEdge=searchFlow==0?1:0;
            c.drawRect(bounds.left-1,bounds.top-verticalEdge,bounds.right+1,bounds.bottom+verticalEdge,p);
            pathUsed="agsl";
            return true;
        }catch(RuntimeException unsupported){
            shaderFailed=true;runtime=null;
            return false;
        }finally{
            p.setShader(null);
            c.restoreToCount(state);
        }
    }

    public void draw(Canvas c, float cx,float cy,float width,float height,float sx,float sy,
                     float power,float lx,float ly,float pulse,int kind,GlassStyle style,
                     float density,Backdrop backdrop){
        float a=max(0,min(1,power)),w=width*sx,h=height*sy,rad=min(w,h)/2;
        if(w<1||h<1||(style.appearance==GlassStyle.Appearance.INTERACTION&&a<=0))return;
        prepare(style,kind,a);
        style=resolved;
        int save=c.save();
        try{
            bounds.set(cx-w/2,cy-h/2,cx+w/2,cy+h/2);
            if(style.appearance==GlassStyle.Appearance.INTERACTION)c.saveLayerAlpha(bounds,(int)(255*a));
            shape(width,height,sx,sy,kind,style,density);
            c.clipPath(path);
            p.setStyle(Paint.Style.FILL);p.setColor(Color.WHITE);p.setShader(null);
            boolean useBackdrop=clip==null&&backdrop!=null&&(!(backdrop instanceof LiveBackdrop)||((LiveBackdrop)backdrop).available())&&style.quality!=GlassStyle.Quality.LIGHT;
            float day=.3f;
            int tint=Color.rgb(203,219,245);
            pathUsed="layered";
            if(useBackdrop){
                // Keep allocation stable during press and stretch. Cap at a local 2 MP patch.
                int pad=(int)ceil(32*density);
                float capacity=kind==PANEL?1.06f:1.65f;
                int pw=(int)ceil(width*capacity)+2*pad,ph=(int)ceil(height*capacity)+2*pad;
                useBackdrop=pw<=4096&&ph<=4096&&(long)pw*ph<=2097152L;
                if(useBackdrop){
                    // Quantized prefilter footprint stays fixed while a nested press blends.
                    float blur=style.material<0?(kind==THUMB?1.9f:3.7f):18;
                    patch(pw,ph,max(1,round(density*max(0,style.frost)*blur)));
                    bitmap.eraseColor(Color.TRANSPARENT);
                    int state=input.save();
                    input.translate(pw/2f-cx,ph/2f-cy);
                    try{backdrop.draw(input);}
                    catch(IllegalArgumentException|IllegalStateException unsupported){
                        // A hardware-only image, recycled source or temporary surface may not be readable.
                        useBackdrop=false;
                    }finally{input.restoreToCount(state);}
                }
                if(useBackdrop){
                    if(Build.VERSION.SDK_INT>=33&&c.isHardwareAccelerated()&&!shaderFailed&&style.quality!=GlassStyle.Quality.STANDARD){
                        try{if(runtime==null)runtime=new GlassShader();}
                        catch(RuntimeException ex){shaderFailed=true;}
                    }
                    small.eraseColor(Color.TRANSPARENT);filtered.eraseColor(Color.TRANSPARENT);
                    sample.set(0,0,small.getWidth(),small.getHeight());mini.drawBitmap(bitmap,null,sample,p);
                    sample.set(0,0,pw,ph);output.drawBitmap(small,null,sample,p);
                    if(c.isHardwareAccelerated()&&runtime!=null&&!shaderFailed&&style.quality!=GlassStyle.Quality.STANDARD){
                        int shaderSave=c.save();
                        try{
                            Shader sh=runtime.bind(bitmap,filtered,pw/2f,ph/2f,w,h,density,sx,sy,
                                    a,lx,ly,pulse,kind,style,corners,0,null,false);
                            c.translate(cx-pw/2f,cy-ph/2f);
                            p.setShader(sh);c.drawRect(0,0,pw,ph,p);
                            p.setShader(null);pathUsed="agsl";
                        }catch(RuntimeException ex){shaderFailed=true;runtime=null;p.setShader(null);}
                        finally{c.restoreToCount(shaderSave);}
                    }
                    if("agsl".equals(pathUsed)){
                        if(kind==PANEL||kind==BUTTON)protect(c,style,density,true);
                        return;
                    }
                    project(c,cx,cy,w,h,rad,a,density,kind,style);
                    int rgb=small.getPixel(small.getWidth()/2,small.getHeight()/2);
                    day=(Color.red(rgb)*.21f+Color.green(rgb)*.72f+Color.blue(rgb)*.07f)/255;
                    tint=Color.rgb(179+Color.red(rgb)/4,186+Color.green(rgb)/4,192+Color.blue(rgb)/4);
                }
            }
            if(!style.ambient){day=.45f;tint=Color.rgb(203,219,245);}
            float gain=style.reflection==GlassStyle.Reflection.CRYSTAL?1:
                 (style.reflection==GlassStyle.Reflection.SOFT?.55f:.29f)*(.85f+.28f*day);
            int base=kind==PILL?70:(kind==THUMB?52:39);
            p.setColor(tint);p.setAlpha((int)min(180,base*(gain*(1-style.clarity)+.08f*style.clarity)*style.opacity*(useBackdrop?.6f:1f)));
            c.drawPath(path,p);
            if(kind==PANEL){
                p.setColor(style.darkInk()?0xfff6fbff:0xff061329);
                float adaptive=style.ambient?(style.darkInk()?1-day:day):0;
                p.setAlpha((int)min(215,255*(1-.94f*style.clarity)*style.opacity*(.1f+.12f*style.material+
                    .3f*adaptive+(useBackdrop?0:.17f))));
                c.drawPaint(p);
            }
            gain=min(1,gain*style.shine);
            if(useBackdrop&&style.ambient&&day>.60f&&!style.darkInk()){p.setColor(0x38031624);p.setAlpha(round(56*(1-style.clarity)));c.drawPaint(p);}
            float ox=w*(.38f-.22f*lx),oy=h*(.44f-.24f*ly);
            p.setColor(Color.WHITE);
            p.setShader(new LinearGradient(cx-ox,cy-oy,cx+ox,cy+oy,0x62f4fbff,0x05244677,Shader.TileMode.CLAMP));
            p.setAlpha((int)(gain*160*(1-style.clarity)));c.drawPaint(p);
            if(a>.001f&&style.glint&&!style.reduced()){
                p.setShader(new RadialGradient(cx+lx*w*.44f,cy+ly*h*.44f,rad*1.45f,0x9fffffff,0x00e6f4ff,Shader.TileMode.CLAMP));
                p.setAlpha((int)(255*gain*a));c.drawPaint(p);
            }
            p.setShader(new LinearGradient(cx-ox,cy-oy,cx+ox,cy+oy,
                new int[]{Color.WHITE,0x60e8f6ff,0x167393ac,0x64b2cced,Color.WHITE},
                new float[]{0,.27f,.5f,.78f,1},Shader.TileMode.CLAMP));
            p.setAlpha((int)(gain*255));p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(density*(1.1f+.45f*a));inner.set(bounds);
            float gap=p.getStrokeWidth()*.5f;inner.inset(gap,gap);
            p.setStrokeWidth(p.getStrokeWidth()*2);c.drawPath(path,p);
            if(kind==PANEL||kind==BUTTON)protect(c,style,density,useBackdrop);
        }finally{p.setShader(null);c.restoreToCount(save);}
    }
}
