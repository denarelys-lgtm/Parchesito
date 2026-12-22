# Análisis técnico: sustituir la cámara del directo por un MP4

**Estado:** investigación de integración. Todavía no hay una implementación MP4 ni un APK con esta función.

## Qué se inspeccionó

El APK original de Tango se descargó y descompiló mediante GitHub Actions. El informe completo está en el artefacto `tango-camera-api-report` del workflow [Inspect Tango camera APIs](https://github.com/denarelys-lgtm/Parchesito/actions/runs/51193251539).

Clases relevantes encontradas:

- `com.sgiggle.videoio.VideoEffectExternal`: interfaz para efectos externos.
- `com.sgiggle.videoio.impl.TangoVideoProcessor`: procesador que recibe efectos externos.
- `com.sgiggle.videoio.impl.TangoVideoViewController`: controlador que administra el procesador y el renderizado.
- `defpackage.wo3`: procesador Banuba que trabaja con fotogramas en tiempo real.
- `defpackage.ca00`: crea un `EffectPlayer` Banuba y configura su tamaño y `FrameProcessor`.

## Contratos confirmados en el APK

`VideoEffectExternal` declara:

```java
Result render(int p1, int p2, int p3, int p4, int options, long timestamp);
int start();
void stop();
```

La interfaz anidada `Result` expone:

```java
int texture();
long timestamp();
```

El procesador Tango contiene `applyExternalEffect(VideoEffectExternal)`, que llega a una llamada JNI. El controlador de vista delega el registro del efecto al procesador.

## Lo que falta demostrar antes de implementar

- El significado exacto y el orden de los cinco parámetros enteros de `render`.
- El formato, propiedad y ciclo de vida de la textura OpenGL que debe devolver `Result`.
- El hilo/contexto EGL en el que se ejecutan `start`, `render` y `stop`.
- Si el controlador activo durante un directo permite registrar el efecto en caliente y cómo se restaura la cámara.

El descompilador no pudo reconstruir `me.tango.media.srt.media.VideoViewControllerImpl`; además, el cuerpo de un método de seis parámetros de `wo3` quedó sin decompilar automáticamente. Por eso no se debe asumir todavía que esos parámetros son dimensiones ni publicar una implementación especulativa.

## Diseño funcional previsto

Cuando el contrato quede confirmado, la función deberá permitir elegir un MP4 desde el selector de archivos Android, conservar el permiso de lectura, reproducirlo en bucle, ajustar el encuadre vertical 9:16 con recorte para llenar el área y volver a la cámara real. El vídeo debe entrar en el flujo que reciben los espectadores; una superposición en pantalla no cumple el objetivo.

## Evidencia

- [Workflow de inspección y artefacto](https://github.com/denarelys-lgtm/Parchesito/actions/runs/51193251539)
- [Código actual del módulo](https://github.com/denarelys-lgtm/Parchesito/tree/main/app/src/main/java/demo/enfoque)
- [Historial de commits](https://github.com/denarelys-lgtm/Parchesito/commits/main)
