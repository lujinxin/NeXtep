/* Copyright (c) 2026 Qyin24 | SPDX-License-Identifier: MIT */
package com.qyin.liquidglass;

import android.content.res.Configuration;
import android.os.Build;
import android.animation.ValueAnimator;

/** Copy a style for a local override. All durations are dimensionless multipliers. */
public final class GlassStyle {
    public enum Reflection { CRYSTAL, SOFT, SUBTLE }
    public enum Appearance { PERSISTENT, INTERACTION }
    public enum Quality { AUTO, HIGH, STANDARD, LIGHT }
    public enum TabMode { SMOOTH, LENS, ORIGINAL }
    public TabMode tabMode=TabMode.SMOOTH;
    public float tabIconScale=1.18f,tabTextScale=1.08f;
    public boolean tabMask=true,tabAccent=true;
    public enum ContentMotion { AUTO, FOLLOW, SUBTLE, FIXED }
    public ContentMotion contentMotion=ContentMotion.AUTO;
    public float contentGain(boolean button){
        if(contentMotion==ContentMotion.AUTO)return button?1f:0f;
        return contentMotion==ContentMotion.FOLLOW?1f:contentMotion==ContentMotion.SUBTLE?.35f:0f;
    }
    public enum Nesting { BLEND, THROUGH, INHERIT }
    /** 0 is clear water, 1 is matte. A negative value keeps the type's default. */
    public float material=-1, shine=1, damping=1;
    public boolean ambient=true, glint=true;
    public Nesting nesting=Nesting.BLEND;
    public static final String VERSION = "3.0.1";
    public Reflection reflection = Reflection.SOFT;
    public Appearance appearance = Appearance.PERSISTENT;
    public Quality quality = Quality.AUTO;
    public boolean reduceMotion, play, highlight=true;
    /** Optional optical cleanup and corner continuity. Zero preserves existing projects. */
    public float clarity, smoothing;
    /** Normalized content bounds. Set by the host after layout, never by a recipe. */
    android.graphics.RectF readZone;
    public GlassStyle readZone(float left,float top,float right,float bottom){
        if(!(0<=left && left<right && right<=1 && 0<=top && top<bottom && bottom<=1))
            throw new IllegalArgumentException("Expected normalized content bounds");
        readZone=new android.graphics.RectF(left,top,right,bottom);
        return this;
    }
    public GlassStyle clearReadZone(){readZone=null;return this;}
    public float thickness=1, refraction=1, frost=1, opacity=1;
    public float elasticity=1, stretch=1, follow=1, release=1;
    public int accent=0xff87e6cd, foreground=0xffffffff;
    // TL, TR, BR, BL, in dp. A null list uses the native capsule or surface default.
    float[] corners;
    public GlassStyle corners(float tl,float tr,float br,float bl){
        corners=new float[]{Math.max(0,tl),Math.max(0,tr),Math.max(0,br),Math.max(0,bl)};
        return this;
    }
    public GlassStyle radius(float r){return corners(r,r,r,r);}
    public GlassStyle() {}
    public GlassStyle(GlassStyle other) { set(other); if(corners!=null)corners=corners.clone(); }
    void set(GlassStyle other) {
        tabMode=other.tabMode;tabIconScale=other.tabIconScale;tabTextScale=other.tabTextScale;
        tabMask=other.tabMask;tabAccent=other.tabAccent;
        contentMotion=other.contentMotion;clarity=other.clarity; smoothing=other.smoothing; readZone=other.readZone;
        reflection=other.reflection; appearance=other.appearance; quality=other.quality;
        reduceMotion=other.reduceMotion; play=other.play; highlight=other.highlight; thickness=other.thickness;
        refraction=other.refraction; frost=other.frost; opacity=other.opacity;
        elasticity=other.elasticity; stretch=other.stretch; follow=other.follow; release=other.release;
        material=other.material;ambient=other.ambient;glint=other.glint;nesting=other.nesting;
        shine=other.shine;damping=other.damping;
        corners=other.corners;governor=other.governor;
        accent=other.accent;foreground=other.foreground;
    }
    /** Optional shared window budget. Values describe active frames, never idle time. */
    public Governor governor;
    public static final class Governor {
        public float refreshRate=60;
        private int level,bad,good,cooldown,probe,retry;
        private long last;
        public Quality tier(){return level==0?Quality.HIGH:level==1?Quality.STANDARD:Quality.LIGHT;}
        public void frame(long nanos){
            long d=nanos-last;
            if(d<4000000L)return;
            last=nanos;
            // Infrequent media ticks and focus changes are not a stream of missed frames.
            if(d>120000000L){
                bad=good=0;
                if(d>=1200000000L){level=0;cooldown=probe=retry=0;}
                return;
            }
            sample(d/1000000f);
        }
        public void sample(float ms){
            float budget=1000f/Math.max(24,Math.min(240,refreshRate));
            boolean slow=ms>budget*1.43f;
            bad=slow?bad+1:Math.max(0,bad-2);good=slow?0:good+1;
            if(probe>0)probe--;
            if(cooldown>0){cooldown--;return;}
            int step=bad>=10&&level<2?1:good>=180+retry&&level>0?-1:0;
            if(step!=0){
                retry=step>0&&probe>0?Math.min(2700,720+2*retry):0;
                probe=step<0?120:0;
                level+=step;bad=good=0;cooldown=step<0?48:24;
            }
        }
    }
    public static GlassStyle themed(Configuration c, GlassStyle day, GlassStyle night) {
        return (c.uiMode & Configuration.UI_MODE_NIGHT_MASK)==Configuration.UI_MODE_NIGHT_YES ? night : day;
    }
    public boolean darkInk(){
        return .213f*android.graphics.Color.red(foreground)+.715f*android.graphics.Color.green(foreground)
            +.072f*android.graphics.Color.blue(foreground)<128;
    }
    public boolean reduced(){
        return reduceMotion || (Build.VERSION.SDK_INT>=26 && !ValueAnimator.areAnimatorsEnabled());
    }
}
