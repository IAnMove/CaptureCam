# Guía de Play Console para CaptureCam

Todo lo que hay que rellenar al publicar, con los textos listos para copiar.
Los datos de la ficha (títulos, descripciones, capturas, gráficos) están en `fastlane/metadata/android/<idioma>/`, con la
estructura de [fastlane supply](https://docs.fastlane.tools/actions/supply/): `title.txt`, `short_description.txt`,
`full_description.txt` e `images/` (`icon.png` y `featureGraphic.png` solo en el idioma por defecto, `en-US`;
`phoneScreenshots/` en los idiomas que tienen capturas propias) y `changelogs/<versionCode>.txt` con las notas de cada
versión. Cualquier herramienta (fastlane, un script, un bot o tú a mano) puede leerla tal cual.

## 1. Antes de subir nada

1. Cuenta de desarrollador: 25 $ de pago único y verificación de identidad (documento oficial y tarjeta a tu nombre).
2. **Cuenta personal creada después del 13-nov-2023:** antes de poder publicar hay que hacer una **prueba cerrada con
   al menos 12 testers apuntados durante 14 días seguidos**. Con cuenta de organización no se pide.
3. **Web `iaen.es/android` publicada (11-oct-2026).** La política de privacidad y la página de la app viven en
   `https://iaen.es/android/capturecam/privacy/` y `https://iaen.es/android/capturecam/` (repo `IAnMove/home`,
   rama `main`, se despliega sola en ~90 s). Play exige la política en una URL pública antes de enviar, y la app
   enlaza a ella desde «Acerca de». La app y la web enlazan también al repositorio público
   `https://github.com/IAnMove/CaptureCam`.
4. El repositorio incluye `LICENSE` (Apache 2.0) y `NOTICE`. La ficha dice «gratuita y de código abierto» en todos los idiomas.
5. El identificador `es.iaen.capturecam` es **permanente** una vez publicada la app.

## 2. Subir la app

- Archivo: `app/build/outputs/bundle/release/app-release.aab` (`./gradlew bundleRelease`).
- La 1.3 (`versionCode 4`) ya está compilada y firmada: `capturecam-1.3-4.aab`, en la release `v1.3` del repositorio.
  SHA-256 del archivo: `5fba6cd750d37cc5d859ec886139f71c77612c89627753d20f0887d4a6f73d7e`.
- Activa **Play App Signing** cuando te lo pida: Google guarda la clave final y tú conservas la **clave de subida**
  (`~/keystores/capturecam-upload.jks` + `keystore.properties`). **Haz copia de seguridad de las dos cosas** en un sitio
  distinto de este ordenador (gestor de contraseñas o disco cifrado). Si perdieras la clave de subida habría que pedir
  un restablecimiento a Google.
- Cada subida nueva necesita un `versionCode` mayor (`app/build.gradle.kts`).

## 3. Ficha principal

| Campo | Valor |
| --- | --- |
| Nombre y descripciones | `fastlane/metadata/android/<idioma>/title.txt`, `short_description.txt`, `full_description.txt` (87 idiomas: 74 textos y 13 variantes copiadas; la interfaz de la app está en 24) |
| Notas de la versión | `fastlane/metadata/android/<idioma>/changelogs/4.txt` (1.3, en los 87 idiomas) y `3.txt` (1.2, en 24); ≤ 500 caracteres |
| Idioma predeterminado | English (en-US) |
| Categoría | Herramientas (Tools) |
| Icono | `fastlane/metadata/android/en-US/images/icon.png` |
| Imagen destacada | `fastlane/metadata/android/en-US/images/featureGraphic.png` |
| Capturas de teléfono | `fastlane/metadata/android/en-US/images/phoneScreenshots/` (7, orden 1 a 7). `es-ES` tiene 8 (4 son copias pequeñas de 360×640 de las otras 4) y los otros 18 idiomas de la 1.0, 4 propias; el resto no lleva y Play enseña las de `en-US`. **Al actualizar la ficha, sube solo los textos**: las imágenes que ya hay en Play son las mismas, mejor ordenadas y sin las copias pequeñas |
| Correo de contacto | El que prefieras; **es público** en la ficha |
| Política de privacidad | `https://iaen.es/android/capturecam/privacy/` (el texto original está en `PRIVACY.md`) |
| Sitio web | `https://iaen.es/android/capturecam/` |

No menciones otras apps de grabación en la ficha.

## 4. Contenido de la app

- **Anuncios:** la app no contiene anuncios.
- **Acceso a la app:** no hay restricciones, no hace falta cuenta ni credenciales.
- **Clasificación de contenido:** categoría «Utilidad, productividad, comunicación u otras». Todas las respuestas «No».
- **Público objetivo:** 13 años o más. No está dirigida a niños.
- **Seguridad de los datos:** no recopila ni comparte ningún dato. No hace falta declarar cifrado ni borrado. Sigue igual en la 1.2: la imagen de la cámara solo queda dentro del vídeo, en el móvil, y nada sale del dispositivo (Play solo cuenta como «recogido» lo que sale del móvil).
- **Apps de noticias, gobierno, finanzas, salud:** ninguna.

## 5. Declaración de servicios en primer plano

Play pide una descripción y un **vídeo de demostración** (enlace a YouTube «no listado») por cada tipo.
El vídeo está en `store/demo/` (grabado antes de añadir el sonido de las apps; sigue siendo válido) y recorre: abrir la app → activar micrófono → pulsar grabar → aviso de captura →
cuenta atrás → grabación con notificación → detener → vista previa.

**Tipo `mediaProjection`** (caso de uso: grabación con MediaProjection)

> CaptureCam is a screen recorder. When the user taps Record and accepts Android's system screen-capture prompt, the
> app starts a foreground service of type mediaProjection that records the screen to an MP4 file until the user taps
> Stop. The service shows a persistent notification with Pause and Stop controls, and the Android capture indicator is
> visible while it runs. By default it also captures the sound played by the recorded apps (Android's audio playback
> capture, tied to the same screen-capture consent) and stores it in the video file.

*Si el sistema interrumpe la tarea:* «The recording ends early and the part already captured is saved as a video.
The user is notified and can start a new recording.»

**Tipo `microphone`**

> Optional feature. If the user turns on "Record microphone" and grants the microphone permission, the same foreground
> service also uses the microphone type so the app can keep capturing the user's voice while the screen is being
> recorded, even when the user is in another app. Audio is stored only inside the video file. Nothing is sent anywhere.

*Si el sistema interrumpe la tarea:* «The recording continues without audio or ends early; the captured part is saved.»

**Tipo `camera`** (desde la 1.2)

> Optional feature ("Front camera bubble", off by default). While a screen recording is running, the same foreground
> service shows the front camera in a small floating bubble over the screen so the user's face appears in the screen
> recording. The camera is only opened while recording with this option on (or after the user turns it on from the
> recording notification or the floating button), and it is closed when the recording stops or the user hides it.
> The camera image is never saved on its own: it is only part of the recorded video. Nothing is sent anywhere.

*Si el sistema interrumpe la tarea:* «The camera bubble disappears and the screen recording continues without it.»

El vídeo de `store/demo/` no enseña la cámara: para la 1.2 hay que grabar uno nuevo que active «Burbuja con cámara
frontal», pulse Grabar, acepte el aviso y muestre la burbuja moviéndose sobre otra app hasta parar.

## 6. Permisos

| Permiso | Para qué | Texto de justificación |
| --- | --- | --- |
| `RECORD_AUDIO` | Sonido de las apps (activado por defecto) y micrófono, opcional | Required by Android to capture the sound played by the apps being recorded ("Record app sound", on by default) and, if the user enables "Record microphone", the microphone. Audio is stored only inside the video file and never leaves the device. |
| `POST_NOTIFICATIONS` | Controles de grabación y aviso de vídeo guardado | Shows the recording controls (Pause/Stop) and tells the user when a video is saved. |
| `CAMERA` | Burbuja con la cámara frontal, opcional (1.2) | Optional "Front camera bubble": shows the front camera over the screen during a screen recording so the user's face is part of the video. Requested only when the user turns the option on; the app works normally if it is denied. The image is only stored inside the video file. |
| `SYSTEM_ALERT_WINDOW` | Cuenta atrás 3-2-1, burbuja de la cámara y botón flotante, opcionales | Used to draw the 3-second countdown, the optional front camera bubble and the optional floating record button over other apps. All are optional: the app explains the permission before asking and works without it. |
| `FOREGROUND_SERVICE*` | Servicio de grabación (`mediaProjection`, `microphone` y, desde la 1.2, `camera`) | See section 5. |

No he podido comprobar si Play exige una declaración específica para `SYSTEM_ALERT_WINDOW`. Si el revisor lo cuestiona,
la alternativa es retirar ese permiso y la cuenta atrás en pantalla (quedaría solo en la notificación).

## 6 bis. Cambios de la 1.3 (versionCode 4)

- **Sin permisos nuevos ni tipos de servicio en primer plano nuevos.** El manifiesto pide lo mismo que la 1.2 y sigue
  sin `INTERNET`. No hay que tocar las declaraciones de la sección 5 ni la de seguridad de los datos: las copias
  recortadas y los fotogramas (PNG en `Pictures/CaptureCam`) se quedan en el móvil.
- **Compresión y recorte con la app en segundo plano.** Antes, un hilo suelto: en Android 14+ la app quedaba congelada
  al salir y la copia se paraba. Ahora, mientras trabaja, la app tiene en marcha un job de JobScheduler sin
  restricciones (`KeepAliveJob`, `BIND_JOB_SERVICE`). No es un servicio en primer plano, así que **no necesita
  declaración en Play** (se descartó el tipo `mediaProcessing`, que sí la pide y solo existe en Android 15+). El
  sistema puede parar el job (Doze, batería baja o, si va justo de recursos, a los 10 minutos); entonces se vuelve a
  programar y, en el peor caso, la copia sigue al volver a la app, como antes. El aviso «mantén la app abierta» se
  deja igual hasta comprobarlo en móviles reales.
- **Tipo `camera` del servicio: se mantiene como en la 1.2.** Se pide siempre que estén concedidos la cámara y
  «Aparecer encima», aunque la burbuja empiece apagada. Pedirlo solo con la burbuja activa obligaría a quitar la
  opción de encenderla a mitad de grabación o a añadir el tipo después con `startForeground` desde segundo plano,
  algo que Android 14+ puede rechazar y que no se ha podido probar. Pedir el tipo no abre la cámara ni enciende su
  indicador (eso solo pasa al mostrar la burbuja), y la declaración de Play es la misma porque el manifiesto ya
  declara `camera`. Si un revisor lo cuestiona, el experimento pendiente es pedirlo solo con la burbuja activa y,
  al encenderla durante la grabación, llamar otra vez a `startForeground` con el tipo `camera` dentro de un
  `try/catch`.
- **«Valorar en Google Play»** abre `market://details?id=es.iaen.capturecam` y, si no hay Play Store, la web. La
  sugerencia sale una sola vez, como tarjeta en la pantalla principal, tras la tercera grabación guardada.
- **Pruebas JVM:** `app/src/test` usa JUnit 4 solo como `testImplementation`; no entra en la app.

## 7. Prueba cerrada (cuenta personal)

1. Producción → pruebas → **Pruebas cerradas** → crear pista, subir el `.aab`.
2. Crear una lista de testers (correos de Google) o un Grupo de Google; **12 o más**.
3. Compartir el enlace de participación. Cada tester debe aceptar y **mantenerse apuntado 14 días seguidos**.
4. Pasados los 14 días: Panel → «Solicitar acceso a producción» y responder el cuestionario.
5. Después, crear la versión de producción con el mismo `.aab` (o uno nuevo).

## 8. Revisar antes de enviar

- Las traducciones de la app y de la ficha están hechas sin revisión de nativos: conviene que alguien revise los
  idiomas que más te importen antes de la versión de producción.
- Los nombres de permisos y carpetas (p. ej. «Aparecer encima») varían según el fabricante y la versión de Android.
