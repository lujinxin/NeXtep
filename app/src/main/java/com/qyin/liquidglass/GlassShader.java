/* Copyright (c) 2026 Qyin24 | SPDX-License-Identifier: MIT */
package com.qyin.liquidglass;

import android.annotation.TargetApi;
import android.graphics.*;

/** Isolated API 33+ path. Shader coordinates are density-independent viewport pixels. */
@TargetApi(33)
final class GlassShader {
    private static final String SOURCE =
        "uniform shader scene;\n" +
        "uniform shader frosted;\n" +
        "uniform float density;\n" +
        "uniform float4 box;\n" +
        "uniform float4 corners;\n" +
        "uniform float shine;\n" +
        "uniform float amount;\n" +
        "uniform float ambient;\n" +
        "uniform float glint;\n" +
        "uniform float2 stretch;\n" +
        "uniform float2 light;\n" +
        "uniform float2 atlasSize;\n" +
        "uniform float kind;\n" +
        "uniform float power;\n" +
        "uniform float pulse;\n" +
        "uniform float pixel;\n" +
        "uniform float bend;\n" +
        "uniform float focus;\n" +
        "uniform float finish;\n" +
        "uniform float thickness;\n" +
        "uniform float frost;\n" +
        "uniform float coat;\n" +
        "uniform float darkInk;\n" +
        "uniform float clarity;\n" +
        "uniform float smoothing;\n" +
        "uniform float searchFlow;\n" +
        "uniform float transparentOutside;\n" +
        "float4 samplescene(float2 v){return float4(scene.eval(v*atlasSize*density));}\n" +
        "float4 samplefrosted(float2 v){return float4(frosted.eval(v*atlasSize*density));}\n" +
        "const float3 L=float3(.2126,.7152,.0722);\n" +
        "float sq(float a){return a*a;}\n" +
        "float sat(float a){return clamp(a,0.,1.);}\n" +
        "float band(float x,float w){return exp(-sq(x/w));}\n" +
        "float3 rich(float3 rgb,float k){\n" +
        " float y=dot(rgb,L);\n" +
        " float3 v=rgb-y;\n" +
        " // Increase chroma without throwing away the dark detail in the photograph.\n" +
        " float headroom=min(y/(.0001-min(0.,min(v.r,min(v.g,v.b)))),\n" +
        "                    (1.-y)/(.0001+max(0.,max(v.r,max(v.g,v.b)))));\n" +
        " return y+v*min(k,max(1.,headroom));\n" +
        "}\n" +
        "\n" +
        "// Only the reflected light goes through this curve.\n" +
        "float3 temper(float3 body,float3 gleam,float3 tint,float daylight,float pressure,float thin,float faint){\n" +
        " float energy=max(0.,dot(gleam,L));\n" +
        " float peak=mix(.563,.317,faint)+mix(.24,.187,faint)*daylight;\n" +
        " peak+=pressure*mix(.16,.119,faint)*(1.-.48*daylight);\n" +
        " float lobe=mix(mix(.395,.16,faint),1.,thin);\n" +
        " float intensity=(1.-exp(-energy*mix(1.41,1.23,faint)))*peak*lobe;\n" +
        " float3 silver=tint+.13*(gleam-float3(energy));\n" +
        " return body+max(float3(0.),1.-body)*intensity*silver;\n" +
        "}\n" +
        "float4 lens(float2 local){\n" +
        " bool search=searchFlow!=0.;\n" +
        " bool panel=kind>3.5,thumb=kind>2.5&&kind<3.5,button=kind<.5||thumb,base=kind>.5&&kind<1.5,tab=kind>1.5&&kind<2.5;\n" +
        " float down=sat(power);\n" +
        " // The material follows the exact resting silhouette after the button's transform.\n" +
        " float2 b=box.zw/stretch;\n" +
        " float2 u=local/box.zw;\n" +
        " float2 model=local/stretch;\n" +
        " float r=min(b.x,b.y);\n" +
        " // Rounded rectangle with independently normalized corners. This also handles\n" +
        " // a radius extending beyond a quadrant, e.g. a single large top corner.\n" +
        " float2 q=model+b;\n" +
        " float2 gap=b-abs(model);\n" +
        " float d=min(gap.x,gap.y);\n" +
        " float2 normal=gap.x<gap.y?float2(sign(model.x),0.):float2(0.,sign(model.y));\n" +
        " float rad=-1.;\n" +
        " float2 delta=float2(0.);\n" +
        " if(q.x<corners.x&&q.y<corners.x){rad=corners.x;delta=q-float2(rad);}\n" +
        " else if(2.*b.x-q.x<corners.y&&q.y<corners.y){rad=corners.y;delta=q-float2(2.*b.x-rad,rad);}\n" +
        " else if(2.*b.x-q.x<corners.z&&2.*b.y-q.y<corners.z){rad=corners.z;delta=q-2.*b+float2(rad);}\n" +
        " else if(q.x<corners.w&&2.*b.y-q.y<corners.w){rad=corners.w;delta=q-float2(rad,2.*b.y-rad);}\n" +
        " if(rad>0.){\n" +
        "  float dist=length(delta);\n" +
        "  normal=delta;\n" +
        "  if(smoothing>0.){\n" +
        "   // Blend circular and fourth-order corner distances. Differentiate the\n" +
        "   // same field for the reflected light, including anisotropic press scale.\n" +
        "   float2 v=delta/max(rad,.0001);\n" +
        "   float n4=sqrt(sqrt(dot(v*v,v*v)));\n" +
        "   normal=mix(delta/max(dist,.00001),v*v*v/max(n4*n4*n4,.00001),smoothing);\n" +
        "   dist=mix(dist,rad*n4,smoothing);\n" +
        "  }\n" +
        "  d=rad-dist;normal/=stretch;normal/=max(length(normal),.00001);\n" +
        " }\n" +
        " if(search){\n" +
        "  // A single tangent-continuous contour gives the neck one external glass edge.\n" +
        "  float2 p=float2(local.x*searchFlow+b.x,local.y);\n" +
        "  float extension=max(0.,2.*(b.x-r));\n" +
        "  float opening=smoothstep(0.,1.35*r,extension);\n" +
        "  float fieldRadius=r*(1.-.10*opening);\n" +
        "  float end=2.*b.x-fieldRadius;\n" +
        "  float bridge=min(end,r+1.76*r);\n" +
        "  float waist=mix(r,bridge,.49);\n" +
        "  float waistHeight=r*(1.-.37*opening);\n" +
        "  if(p.x<r||p.x>end){\n" +
        "   bool onHead=p.x<r;\n" +
        "   float2 delta=p-float2(onHead?r:end,0.);\n" +
        "   d=(onHead?r:fieldRadius)-length(delta);\n" +
        "   normal=delta/max(length(delta),.0001);\n" +
        "  }else{\n" +
        "   float profile=fieldRadius,slope=0.;\n" +
        "   if(p.x<bridge){\n" +
        "    bool lead=p.x<waist;\n" +
        "    float span=max(.001,lead?waist-r:bridge-waist);\n" +
        "    float progress=sat((p.x-(lead?r:waist))/span);\n" +
        "    float fromHeight=lead?r:waistHeight,toHeight=lead?waistHeight:fieldRadius;\n" +
        "    profile=mix(fromHeight,toHeight,progress*progress*(3.-2.*progress));\n" +
        "    slope=(toHeight-fromHeight)*6.*progress*(1.-progress)/span;\n" +
        "   }\n" +
        "   float lengthCorrection=inversesqrt(1.+slope*slope);\n" +
        "   d=(profile-abs(p.y))*lengthCorrection;\n" +
        "   normal=float2(-slope,sign(p.y))*lengthCorrection;\n" +
        "  }\n" +
        "  normal.x*=searchFlow;\n" +
        " }\n" +
        " float aa=.62*pixel;\n" +
        " if(d < -aa){\n" +
        "  return float4(0.);\n" +
        " }\n" +
        " float2 world=local+box.xy;\n" +
        " // A spacious flat centre, then a rolled lip. Height controls the extent,\n" +
        " // optical travel controls how much scenery is visible inside the lip.\n" +
        " float height=min(.52*r,27.)*(1.+.20*down-.09*pulse);\n" +
        " float travel=min(.86*r,49.)*(1.+.12*down-.08*pulse);\n" +
        " if(panel){height=min(.38*r,15.);travel=min(.58*r,24.);}\n" +
        " if(base){height=min(24.,r*.68);travel=23.;}\n" +
        " if(tab){height=6.+6.*down;travel=4.+11.*down;}\n" +
        " height=max(0.01,min(r,height*thickness*(1.-.36*clarity)));\n" +
        " travel*=1.-.48*clarity;\n" +
        " float t=sat(1.-max(0.,d)/height);\n" +
        " float arc=t*(1.+(button?.68:.22)*(1.-t));\n" +
        " float roll=1.-sqrt(max(0.,1.-arc*arc));\n" +
        " float path=bend*travel*roll;\n" +
        " float2 ray=world-normal*path;\n" +
        " if(thumb)ray=box.xy+(ray-box.xy)*float2(1.-bend*down*.09,1.-bend*down*(.39-.16*u.x*u.x));\n" +
        " float2 uv=(ray)/atlasSize;\n" +
        " // Blur before displacement. Even through a moving lens all samples\n" +
        " // belong to the underlying photo, never to the button's transform.\n" +
        " float4 softSample=samplefrosted(uv),clearSample=samplescene(uv);\n" +
        " float3 soft=softSample.rgb,clear=clearSample.rgb;\n" +
        " float3 c=mix(soft,clear,(.438+.13*down)*(1.-.44*t));\n" +
        " if(thumb)c=mix(soft,clear,.78+.22*down);\n" +
        " if(base||tab){\n" +
        "  float2 off=float2(4.3)/atlasSize;\n" +
        "  c=.28*soft+.18*(samplefrosted(uv+off).rgb+samplefrosted(uv-off).rgb+\n" +
        "    samplefrosted(uv+float2(off.x,-off.y)).rgb+samplefrosted(uv+float2(-off.x,off.y)).rgb);\n" +
        "  c=mix(c,soft,.20+(tab?.28*down:0.));\n" +
        " }\n" +
        " c=mix(clear,c,clamp(frost,0.,1.));\n" +
        " if(amount>=0.){\n" +
        "  float mixIn=sat((.045+.955*amount)*frost);\n" +
        "  c=mix(clear,soft,mixIn);\n" +
        "  if(thumb)c=mix(c,clear,.45+.53*down);\n" +
        " }\n" +
        " // Preserve scene colours in the centre. Only the outer roll carries\n" +
        " // the directional coating. Unknown materials retain their legacy blur.\n" +
        " float3 neutral=amount<0.?c:mix(clear,soft,sat(amount*frost)*(thumb?.55-.53*down:1.));\n" +
        " neutral=mix(neutral,float3(.5),min(1.,max(0.,coat-1.)*.22));\n" +
        " c=rich(c,panel?1.11:button?1.40:1.29);\n" +
        " // Neutral density rises on white clouds, surf and snow. Edge glints are added later.\n" +
        " float bright=smoothstep(.29,.93,dot(c,L));\n" +
        " c*=1.-ambient*bright*mix(button?.34:.38,.055,darkInk);\n" +
        " float2 sun=normalize(float2(-.69,-.74)+light*.52);\n" +
        " float cosine=dot(normal,sun);\n" +
        " float alignment=abs(cosine);\n" +
        " float head=max(cosine,0.),tail=max(-cosine,0.);\n" +
        " float sheen=max(0.,dot(u,sun));\n" +
        " float rim=band(d-.58,aa+.43);\n" +
        " float v_sub=band(d-1.35,1.84);\n" +
        " float nd=1.-t;\n" +
        " float tilt=dot(normal,float2(-sun.y,sun.x));\n" +
        " float edgeWidth=.72+.22*tilt+.23*down-.07*pulse;\n" +
        " float line1=band(d-1.35*edgeWidth,.48+.35*pixel);\n" +
        " float line2=band(d-height*(.23+.048*tilt+.03*down),.65+.032*height);\n" +
        " float meniscus=band(d-height*.21,height*.205);\n" +
        " // Compress two nearby bands from this patch into the curved reflective edge.\n" +
        " float scan=nd*2.25+.08*tilt+.05*pulse-.06*down;\n" +
        " float glancing=band(.025+normal.y*(.484-scan*1.03)-.24*normal.x,.155);\n" +
        " float2 eye=box.xy+float2(.96*local.x,0.);\n" +
        " float3 horizon=samplefrosted((eye+float2(0.,-22.+6.*normal.y))/atlasSize).rgb;\n" +
        " float3 lake=samplefrosted((eye+float2(0.,19.-5.*normal.y))/atlasSize).rgb;\n" +
        " float3 wall=mix(lake*.72,horizon,glancing);\n" +
        " float haze=dot(c,L);\n" +
        " float2 spot=u-light;\n" +
        " float touch=exp(-3.2*dot(spot,spot))*down*glint;\n" +
        " float mirror=band(nd-.215,.13);\n" +
        " float facet=pow(alignment,4.);\n" +
        " float3 reflection=samplefrosted((eye+float2(4.*normal.x,-15.*normal.y))/atlasSize).rgb;\n" +
        " bool toned=finish>.5;\n" +
        " float faint=step(1.5,finish);\n" +
        " // Integrate colours on both sides of the bevel. A continuous curve and\n" +
        " // prefiltered samples avoid a light/dark mode flip during a fast scroll.\n" +
        " float3 field=.34*soft+.22*horizon+.22*lake+.22*reflection;\n" +
        " float day=mix(.45,smoothstep(.048,.82,dot(field,L)),ambient);\n" +
        " float3 tint=clamp(float3(.944,.974,1.)+(field-dot(field,L))*.52*ambient,.74,1.115);\n" +
        " float thin=max(band(d-.90,1.04+.45*aa),.56*line2);\n" +
        " float lift=toned?mix(.64,.36,faint):1.;\n" +
        " if(button){\n" +
        "  float large=smoothstep(34.,68.,r);\n" +
        "  // A narrow secondary reflection samples the environment opposite the light.\n" +
        "  float2 envPoint=box.xy+float2(.91*local.x,-1.4*local.y)-sun*(7.+r*.14);\n" +
        "  float3 env=samplefrosted((envPoint)/atlasSize).rgb;\n" +
        "  float2 spectral=normal*bend*roll*(2.4+2.9*large)/atlasSize;\n" +
        "  float3 through=float3(samplefrosted(uv+spectral).r,soft.g,samplefrosted(uv-spectral).b);\n" +
        "\n" +
        "  c+=(through-soft)*t*1.4;\n" +
        "  float3 transparentBody=c;\n" +
        "  if(toned){\n" +
        "   c=mix(c,tint,mix(.032,.019,faint)+mix(.033,.015,faint)*sheen*sheen);\n" +
        "   c+=tint*(1.-day)*mix(.029,.020,faint);\n" +
        "  }else c=mix(c,float3(.92,.96,1.),.032+.058*sheen*sheen);\n" +
        "  c=mix(transparentBody,c,coat);\n" +
        "  if(thumb)c=mix(c,tint,(.13-.09*down)*coat);\n" +
        "  c*=1.-.135*t*t-.075*band(nd-.32,.21);\n" +
        "  c=mix(c,env,.19*t*t*bend);\n" +
        "  c=mix(c,wall,(.465+.065*down)*meniscus*bend);\n" +
        "  // Fingertip light, with a soft shoulder to preserve the white symbols.\n" +
        "  c+=lift*(.046*down+.34*touch)*(1.-.72*smoothstep(.25,.93,haze));\n" +
        "  c*=1.-(.12-.09*darkInk)*exp(-dot(u,u)*2.8)*smoothstep(.38,.93,haze);\n" +
        "  float3 material=c;\n" +
        "  float spark=pow(max(0.,dot(normal,normalize(float2(-.82,-.49)+.38*light))),22.);\n" +
        "  float pool=pow(max(0.,dot(normal,normalize(float2(.26,.96)-.4*light))),7.);\n" +
        "  c+=float3(.92,.97,1.)*(.035+.27*head*head+.07*tail)*v_sub;\n" +
        "  c+=float3(.65,.86,1.)*(.03+.22*pool)*band(nd-.235-.035*pulse,.073);\n" +
        "  c+=float3(.93,.98,1.)*.55*spark*band(d-height*.17,1.27);\n" +
        "  c+=float3(.62,.75,1.)*pool*(.17+.05*down)*band(nd-.51,.27);\n" +
        "  c+=rim*(.06+.81*facet);\n" +
        "  float entry=pow(head,5.);\n" +
        "  float exitLight=pow(tail,11.);\n" +
        "  c+=reflection*mirror*(.062+.068*(1.-alignment));\n" +
        "  c+=float3(1.,.99,.95)*line1*(.64*entry+.12*exitLight);\n" +
        "  c+=float3(.83,.91,1.)*line2*(.55*exitLight+.21*spark);\n" +
        "  c+=float3(.86,.95,1.)*.125*sheen*sheen;\n" +
        "  c+=.14*band(nd-.47,.048)*spark;\n" +
        "  c+=float3(1.,.92,.83)*band(d-1.35,1.08)*(.36*pow(tail,15.));\n" +
        "  c+=float3(.82,.92,1.)*band(nd-.49,.20)*.19*pow(max(0.,dot(normal,normalize(float2(-.92,-.34)+.25*light))),9.);\n" +
        "  if(toned){\n" +
        "   float3 bounce=tint*pool*band(nd-.32,.13)*mix(.031,.016,faint)*(1.-day);\n" +
        "   c=temper(material+bounce,c-material,tint,day,down,thin,faint);\n" +
        "  }\n" +
        "  c=mix(material,c,shine);\n" +
        " }\n" +
        " if(base||tab){\n" +
        "  float proximity=band((world.x-focus)/max(1.,box.w*2.),1.22);\n" +
        "  c=mix(c,float3(.055,.066,.127),(.19-.102*darkInk)*coat);\n" +
        "  if(toned){\n" +
        "   c+=tint*(mix(.048,.033,faint)+mix(.025,.014,faint)*sheen*sheen);\n" +
        "  }else c+=float3(.88,.93,1.)*(.044+.066*sheen*sheen);\n" +
        "  c+=reflection*(base?.11:.13)*(t*t+.37*mirror);\n" +
        "  c=mix(c,wall,bend*meniscus*(base?.175:.18+.18*down));\n" +
        "  float3 dockBody=c;\n" +
        "  if(!toned)c+=line1*facet*.19;\n" +
        "  if(base){\n" +
        "   c+=lift*power*proximity*.24;\n" +
        "   c*=1.-.14*t;\n" +
        "   dockBody=c;\n" +
        "   if(toned)c+=line1*facet*.19;\n" +
        "   c+=float3(.88,.92,1.)*(rim*(.045+.59*alignment*alignment)+v_sub*(.04+.065*alignment));\n" +
        "   c+=float3(.6,.78,1.)*band(nd-.16,.165)*.16*tail;\n" +
        "   if(toned)c=temper(dockBody,c-dockBody,tint,day,down,thin,faint);\n" +
        "\n" +
        "  }else{\n" +
        "   // Foreground components draw their original text and glyphs independently.\n" +
        "   if(toned)c=mix(c,tint,mix( .142,.102,faint)*coat-.067*down*coat);\n" +
        "   else c=mix(c,float3(.85,.92,1.),(.14-.11*down)*coat);\n" +
        "   // Move the soft edge highlight with the fingertip. Leave the central reading area alone.\n" +
        "   float drift=glint*down*light.x;\n" +
        "   float glimmer=band(u.y+.40+(.23-.085*drift)*u.x,.47);\n" +
        "   c+=lift*horizon*(.046+.09*down)*glimmer;\n" +
        "   c+=lift*float3(.82,.91,1.)*(.035*glimmer+down*(.036+.245*exp(-3.7*dot(spot,spot))));\n" +
        "   dockBody=c;\n" +
        "   if(toned)c+=line1*facet*.19;\n" +
        "   c+=float3(.68,.88,1.)*line2*(.055+.27*tail*down);\n" +
        "   c+=tint*v_sub*.062*max(0.,normal.x*drift);\n" +
        "   c*=1.-(.16+.24*down)*band(d-2.,3.+2.*down);\n" +
        "   c+=float3(.91,.96,1.)*(rim*(.035+alignment*alignment*(.61+.27*down))+\n" +
        "      v_sub*(.05+(.08+.1*down)*head));\n" +
        "   c+=float3(.65,.83,1.)*band(d-4.1,2.4)*(.19+.15*down)*tail;\n" +
        "   if(toned){\n" +
        "    dockBody*=1.-(.16+.24*down)*band(d-2.,3.+2.*down);\n" +
        "    c=temper(dockBody,c-dockBody,tint,day,down,thin,faint);\n" +
        "   }\n" +
        "  }\n" +
        "  c=mix(dockBody,c,shine);\n" +
        " }\n" +
        " if(panel){\n" +
        "  float veil=(.08+.135*max(amount,0.))*coat;\n" +
        "  float3 tone=mix(float3(.028,.065,.13),float3(.974,.985,1.),darkInk);\n" +
        "  c=mix(c,tone,sat(veil+ambient*mix(.26*bright,.44*(1.-bright),darkInk)*coat));\n" +
        "  c=mix(c,wall,bend*meniscus*.17);\n" +
        "  c*=1.-.13*t*t;\n" +
        "  float edge=rim*(.15+.76*facet)+line1*(.12+.28*head)+.075*line2;\n" +
        "  float3 gleam=edge*tint+.052*v_sub+.12*meniscus*tail;\n" +
        "  float3 effect=toned?temper(c,gleam,tint,day,down,thin,faint):c+gleam;\n" +
        "  c=mix(c,effect,shine);\n" +
        " }\n" +
        " if(clarity>0.){\n" +
        "  float edge=max(smoothstep(.08,.94,t),1.-smoothstep(.3,2.6,d));\n" +
        "  c=mix(c,neutral,clarity*(1.-edge*.82));\n" +
        " }\n" +
        " c*=1.-darkInk*day*(.105*rim+.058*v_sub); float alpha=smoothstep(-aa,aa,d);\n" +
        " c=clamp(c,0.,1.);\n" +
        " if(transparentOutside>.5){\n" +
        "  // Preserve the real scene through unsupported or transparent pixels. Keep the optical rim.\n" +
        "  float coverage=samplescene(world/atlasSize).a*max(clearSample.a,softSample.a);\n" +
        "  float reflection=max(c.r,max(c.g,c.b));\n" +
        "  return float4(c*alpha,mix(max(.035,reflection),1.,coverage)*alpha);\n" +
        " }\n" +
        " return float4(c*alpha,alpha);\n" +
        "}\n" +
        "half4 main(float2 p){return half4(lens(p/density-box.xy));}\n";
    private final RuntimeShader program=new RuntimeShader(SOURCE);
    private Bitmap sharp,blur;
    private BitmapShader source,soft;
    private Matrix lastTransform;
    private boolean lastTransparentOutside;

    private BitmapShader texture(Bitmap bitmap,int atlasWidth,int atlasHeight,Matrix transform,boolean decal) {
        Shader.TileMode tile=decal?Shader.TileMode.DECAL:Shader.TileMode.CLAMP;
        BitmapShader shader=new BitmapShader(bitmap,tile,tile);
        shader.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
        Matrix placement=new Matrix();
        placement.setScale((float)atlasWidth/bitmap.getWidth(),(float)atlasHeight/bitmap.getHeight());
        if(transform!=null)placement.postConcat(transform);
        shader.setLocalMatrix(placement);
        return shader;
    }
    Shader bind(Bitmap bitmap,Bitmap filtered,float centerX,float centerY,float width,float height,float density,
            float sx,float sy,float power,float x,float y,float pulse,int kind,GlassStyle style,float[] corners,
            float searchFlow,Matrix textureToCanvas,boolean transparentOutside) {
        if(sharp!=bitmap||filtered!=blur||lastTransparentOutside!=transparentOutside||
                !java.util.Objects.equals(lastTransform,textureToCanvas)){
            sharp=bitmap;blur=filtered;
            lastTransform=textureToCanvas;
            lastTransparentOutside=transparentOutside;
            source=texture(bitmap,bitmap.getWidth(),bitmap.getHeight(),textureToCanvas,transparentOutside);
            soft=texture(filtered,bitmap.getWidth(),bitmap.getHeight(),textureToCanvas,transparentOutside);
        }
        program.setInputShader("scene",source);
        program.setInputShader("frosted",soft);
        float w=bitmap.getWidth()/density,h=bitmap.getHeight()/density;
        program.setFloatUniform("density",density);
        program.setFloatUniform("corners",corners[0]/density,corners[1]/density,corners[2]/density,corners[3]/density);
        program.setFloatUniform("amount",style.material);
        program.setFloatUniform("shine",style.shine);
        program.setFloatUniform("ambient",style.ambient?1f:0f);
        program.setFloatUniform("glint",style.glint&&!style.reduced()?1f:0f);
        program.setFloatUniform("box",centerX/density,centerY/density,width/(density*2),height/(density*2));
        program.setFloatUniform("atlasSize",w,h);
        program.setFloatUniform("stretch",sx,sy);
        program.setFloatUniform("light",x,y);
        program.setFloatUniform("kind",(float)kind);
        program.setFloatUniform("power",power);
        program.setFloatUniform("pulse",pulse);
        program.setFloatUniform("pixel",1f/density);
        program.setFloatUniform("bend",style.refraction);
        program.setFloatUniform("finish",(float)style.reflection.ordinal());
        program.setFloatUniform("focus",centerX/density);
        program.setFloatUniform("frost",style.frost);
        program.setFloatUniform("coat",style.opacity);
        program.setFloatUniform("clarity",style.clarity);
        program.setFloatUniform("smoothing",style.smoothing);
        program.setFloatUniform("darkInk",style.darkInk()?1f:0f);
        program.setFloatUniform("thickness",style.thickness);
        program.setFloatUniform("searchFlow",searchFlow);
        program.setFloatUniform("transparentOutside",transparentOutside?1:0);
        return program;
    }
}
