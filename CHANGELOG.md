# <img src="data/brand/logo.svg" alt="Logo DJ Remoto" width="48" align="middle"> Changelog

Todos los cambios importantes de DJ Remoto se documentan aquí.

## 1.1.1 — 2026-12-25

### Identidad visual

- Nuevo logo unificado: DJ, vinilo y altavoz.
- Aplicado al icono Android, notificaciones, pantalla principal, icono del
  EXE, página del QR, README, changelog y release.
- Iconos PNG e ICO generados sin EXIF ni metadatos de autor.

### Privacidad de distribución

- Compilaciones sin símbolos de depuración ni rutas del equipo.
- Iconos y binarios finales revisados para excluir rutas personales.

## 1.1.0 — 2026-12-25

### Añadido

- Transmisión del audio interno permitido por Android al PC mediante
  `MediaProjection` y `AudioPlaybackCapture`.
- Servicio en primer plano con notificación para detener el audio del móvil.
- Detección de silencio prolongado con aviso cuando la aplicación de origen
  podría estar bloqueando el audio con DRM.
- Apertura en el PC de enlaces compartidos desde YouTube Music, YouTube,
  Spotify y SoundCloud.
- Eliminación individual de pistas al mantener pulsada una entrada.
- Botón para vaciar la cola completa con confirmación.
- Prueba integral local para emparejamiento, seguridad, carga de audio,
  transmisión PCM, eliminación de pistas y vaciado de la cola.

### Mejorado

- El vaciado de la cola espera a que terminen las subidas activas, evitando
  que aparezcan pistas después de vaciarla.
- Detener el audio del móvil libera realmente la salida NAudio antes de
  permitir otra reproducción.
- Los archivos originales abiertos desde el PC no se borran al quitar pistas.
- Los archivos subidos desde el móvil sí se eliminan al retirarlos de la cola.
- El EXE único sigue sin rutas personales del equipo donde se compiló y usa
  las carpetas del usuario que lo ejecuta.

### Probado

- Servidor .NET compilado sin errores ni avisos.
- Android 1.14 compilado con `lintRelease` sin errores.
- Prueba integral del servidor completada.
- Transmisión PCM validada con una señal de 48 kHz estéreo.
- Prueba física realizada en Xiaomi 2506BPN68G con HyperOS 4 / Android 17.

## 1.0 — 2026-12-25

### Añadido

- Ejecutable único portable para Windows x64.
- Apertura automática del QR en el navegador.
- APK de Android incluido dentro del ejecutable.
- Emparejamiento seguro mediante código de 6 cifras y token local.
- Control del audio activo de Windows.
- Reproducción de archivos locales y música enviada desde el móvil.
- Exploración y búsqueda segura de unidades y archivos de audio del PC.
- Control del volumen general, controles multimedia y notificación Android.
- Tema claro/oscuro según el sistema.
- Datos guardados automáticamente por usuario en `%LOCALAPPDATA%`.

### Seguridad

- Acceso protegido por emparejamiento.
- Rechazo de hosts y orígenes externos.
- Límites de tamaño y espacio de la biblioteca.
- Validación del contenido de audio antes de aceptarlo.
