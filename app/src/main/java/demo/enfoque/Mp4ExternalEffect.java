package demo.enfoque;

import android.content.Context;
import android.media.MediaPlayer;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.graphics.SurfaceTexture;
import android.view.Surface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import java.lang.reflect.*;
import java.nio.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Experimental Tango VideoEffectExternal bridge.
 * All GL entry points are called from Tango's external-effect callback thread.
 */
public final class Mp4ExternalEffect implements InvocationHandler {
  private final Context context;
  private final Uri uri;
  private final ClassLoader loader;
  private Object effectProxy;
  private Object resultProxy;
  private MediaPlayer player;
  private SurfaceTexture surfaceTexture;
  private Surface surface;
  private int oesTexture, outputTexture, framebuffer, program;
  private int width, height, videoWidth=9, videoHeight=16;
  private final float[] transform = new float[16];
  private final AtomicBoolean frameAvailable = new AtomicBoolean(false);
  private int positionHandle, texHandle, matrixHandle;
  private static final float[] VERTICES = {-1,-1, 1,-1, -1,1, 1,1};
  private static final FloatBuffer VERTEX_BUFFER = floats(VERTICES);
  private static FloatBuffer floats(float[] a) {
    FloatBuffer b=ByteBuffer.allocateDirect(a.length*4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    b.put(a).position(0); return b;
  }
  private static final String VS =
      "attribute vec4 aPosition; attribute vec2 aTexCoord; uniform mat4 uTexMatrix; varying vec2 vTex;"+
      "void main(){gl_Position=aPosition; vTex=(uTexMatrix*vec4(aTexCoord,0.0,1.0)).xy;}";
  private static final String FS =
      "#extension GL_OES_EGL_image_external : require\n"+
      "precision mediump float; varying vec2 vTex; uniform samplerExternalOES sTexture;"+
      "void main(){gl_FragColor=texture2D(sTexture,vTex);}";

  public Mp4ExternalEffect(Context c, Uri u, ClassLoader cl) {
    context=c.getApplicationContext(); uri=u; loader=cl;
  }

  public Object proxy() throws Exception {
    Class<?> api=Class.forName("com.sgiggle.videoio.VideoEffectExternal",false,loader);
    effectProxy=Proxy.newProxyInstance(loader,new Class<?>[]{api},this);
    return effectProxy;
  }

  @Override public synchronized Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
    String n=method.getName();
    if ("start".equals(n)) { startGl(); return 1; }
    if ("stop".equals(n)) { stopGl(); return null; }
    if ("render".equals(n)) {
      int w=((Integer)args[1]).intValue(), h=((Integer)args[2]).intValue();
      long ts=((Long)args[5]).longValue();
      int tex=renderGl(w,h);
      return makeResult(tex,ts);
    }
    if ("toString".equals(n)) return "Parchesito MP4 external effect";
    if ("hashCode".equals(n)) return System.identityHashCode(proxy);
    if ("equals".equals(n)) return proxy==args[0];
    return null;
  }

  private Object makeResult(final int texture, final long timestamp) throws Exception {
    Class<?> result=Class.forName("com.sgiggle.videoio.VideoEffectExternal$Result",false,loader);
    if (resultProxy==null) resultProxy=Proxy.newProxyInstance(loader,new Class<?>[]{result},
      (p,m,a)-> "texture".equals(m.getName()) ? texture :
                "timestamp".equals(m.getName()) ? timestamp :
                "toString".equals(m.getName()) ? "MP4 frame result" : null);
    // Return a fresh immutable result for each frame.
    return Proxy.newProxyInstance(loader,new Class<?>[]{result},
      (p,m,a)-> "texture".equals(m.getName()) ? texture :
                "timestamp".equals(m.getName()) ? timestamp :
                "toString".equals(m.getName()) ? "MP4 frame result" : null);
  }

  private void startGl() {
    try {
      for(int i=0;i<16;i++) transform[i]=(i%5==0)?1f:0f;
      ensureGl(720,1280);
      MediaMetadataRetriever mmr=new MediaMetadataRetriever();
      try {
        mmr.setDataSource(context,uri);
        String sw=mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
        String sh=mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
        if(sw!=null && sh!=null){videoWidth=Integer.parseInt(sw);videoHeight=Integer.parseInt(sh);}
      } finally { mmr.release(); }
      player=new MediaPlayer();
      player.setDataSource(context,uri);
      player.setSurface(surface);
      player.setLooping(true);
      player.setOnPreparedListener(mp->{ try { mp.start(); } catch(Throwable ignored){} });
      player.setOnErrorListener((mp,what,extra)->true);
      player.prepareAsync();
    } catch(Throwable t) {
      android.util.Log.e("ParchesitoMP4","No se pudo iniciar el vídeo",t);
      releasePlayer();
    }
  }

  private void ensureGl(int w,int h) {
    if(w<=0||h<=0)return;
    if(program==0) {
      int[] t=new int[1];
      GLES20.glGenTextures(1,t,0); oesTexture=t[0];
      GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,oesTexture);
      GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_MIN_FILTER,GLES20.GL_LINEAR);
      GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_MAG_FILTER,GLES20.GL_LINEAR);
      GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_WRAP_S,GLES20.GL_CLAMP_TO_EDGE);
      GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_WRAP_T,GLES20.GL_CLAMP_TO_EDGE);
      surfaceTexture=new SurfaceTexture(oesTexture);
      surfaceTexture.setOnFrameAvailableListener(st->frameAvailable.set(true));
      surface=new Surface(surfaceTexture);
      program=link(VS,FS);
      positionHandle=GLES20.glGetAttribLocation(program,"aPosition");
      texHandle=GLES20.glGetAttribLocation(program,"aTexCoord");
      matrixHandle=GLES20.glGetUniformLocation(program,"uTexMatrix");
    }
    if(outputTexture!=0 && width==w && height==h)return;
    if(framebuffer!=0){GLES20.glDeleteFramebuffers(1,new int[]{framebuffer},0);framebuffer=0;}
    if(outputTexture!=0){GLES20.glDeleteTextures(1,new int[]{outputTexture},0);outputTexture=0;}
    int[] ids=new int[1];
    GLES20.glGenTextures(1,ids,0); outputTexture=ids[0];
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,outputTexture);
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_MIN_FILTER,GLES20.GL_LINEAR);
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_MAG_FILTER,GLES20.GL_LINEAR);
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_WRAP_S,GLES20.GL_CLAMP_TO_EDGE);
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_WRAP_T,GLES20.GL_CLAMP_TO_EDGE);
    GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D,0,GLES20.GL_RGBA,w,h,0,GLES20.GL_RGBA,GLES20.GL_UNSIGNED_BYTE,null);
    GLES20.glGenFramebuffers(1,ids,0); framebuffer=ids[0];
    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER,framebuffer);
    GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER,GLES20.GL_COLOR_ATTACHMENT0,GLES20.GL_TEXTURE_2D,outputTexture,0);
    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER,0);
    width=w;height=h;
    if(surfaceTexture!=null)surfaceTexture.setDefaultBufferSize(videoWidth,videoHeight);
  }

  private int renderGl(int w,int h) {
    if(program==0)startGl();
    if(program==0)return 0;
    ensureGl(w,h);
    if(frameAvailable.getAndSet(false) && surfaceTexture!=null) {
      try { surfaceTexture.updateTexImage(); surfaceTexture.getTransformMatrix(transform); }
      catch(Throwable t){android.util.Log.w("ParchesitoMP4","Frame no disponible",t);}
    }
    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER,framebuffer);
    GLES20.glViewport(0,0,width,height);
    GLES20.glClearColor(0,0,0,1); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
    if(oesTexture!=0) {
      GLES20.glUseProgram(program);
      VERTEX_BUFFER.position(0);
      GLES20.glEnableVertexAttribArray(positionHandle);
      GLES20.glVertexAttribPointer(positionHandle,2,GLES20.GL_FLOAT,false,8,VERTEX_BUFFER);
      FloatBuffer uv=floats(cropCoords());
      GLES20.glEnableVertexAttribArray(texHandle);
      GLES20.glVertexAttribPointer(texHandle,2,GLES20.GL_FLOAT,false,0,uv);
      GLES20.glUniformMatrix4fv(matrixHandle,1,false,transform,0);
      GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
      GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,oesTexture);
      GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP,0,4);
      GLES20.glDisableVertexAttribArray(positionHandle);
      GLES20.glDisableVertexAttribArray(texHandle);
    }
    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER,0);
    return outputTexture;
  }

  // Center-crop source content to the actual output aspect ratio.
  private float[] cropCoords() {
    float target=(float)width/(float)height, source=(float)videoWidth/(float)videoHeight;
    float u0=0,v0=0,u1=1,v1=1;
    if(source>target){float span=target/source;u0=(1-span)/2;u1=1-u0;}
    else {float span=source/target;v0=(1-span)/2;v1=1-v0;}
    return new float[]{u0,v1,u1,v1,u0,v0,u1,v0};
  }

  private int link(String vs,String fs) {
    int v=shader(GLES20.GL_VERTEX_SHADER,vs), f=shader(GLES20.GL_FRAGMENT_SHADER,fs);
    int p=GLES20.glCreateProgram(); GLES20.glAttachShader(p,v); GLES20.glAttachShader(p,f); GLES20.glLinkProgram(p);
    int[] ok=new int[1]; GLES20.glGetProgramiv(p,GLES20.GL_LINK_STATUS,ok,0);
    if(ok[0]==0)throw new RuntimeException("GL link: "+GLES20.glGetProgramInfoLog(p));
    GLES20.glDeleteShader(v);GLES20.glDeleteShader(f);return p;
  }
  private int shader(int type,String source) {
    int s=GLES20.glCreateShader(type);GLES20.glShaderSource(s,source);GLES20.glCompileShader(s);
    int[] ok=new int[1];GLES20.glGetShaderiv(s,GLES20.GL_COMPILE_STATUS,ok,0);
    if(ok[0]==0)throw new RuntimeException("GL shader: "+GLES20.glGetShaderInfoLog(s));
    return s;
  }

  private void releasePlayer() {
    try{if(player!=null){player.setOnPreparedListener(null);player.setOnErrorListener(null);player.stop();player.release();}}catch(Throwable ignored){}
    player=null;
    try{if(surface!=null)surface.release();}catch(Throwable ignored){} surface=null;
    try{if(surfaceTexture!=null)surfaceTexture.release();}catch(Throwable ignored){} surfaceTexture=null;
  }

  private void stopGl() {
    releasePlayer();
    if(framebuffer!=0)GLES20.glDeleteFramebuffers(1,new int[]{framebuffer},0);
    if(outputTexture!=0)GLES20.glDeleteTextures(1,new int[]{outputTexture},0);
    if(oesTexture!=0)GLES20.glDeleteTextures(1,new int[]{oesTexture},0);
    if(program!=0)GLES20.glDeleteProgram(program);
    framebuffer=outputTexture=oesTexture=program=width=height=0;
  }
}
