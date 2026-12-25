# <img src="data/brand/logo.svg" alt="Logo DJ Remoto" width="72" align="middle"> DJ Remoto / ReproductoRed

Controla desde Android la música y el audio que se reproduce en un PC con Windows.

## Descargar y ejecutar

1. Descarga `DJRemoto.exe` desde la release
   [DJ Remoto 1.2.1](../../releases/tag/v1.2.1).
2. Guarda el archivo en una carpeta y ejecútalo.
3. Windows Defender puede preguntar la primera vez: permite el acceso.
4. Se inicia el servicio y se abre automáticamente el navegador con uno o varios códigos QR.
5. Mantén abierta la ventana de DJ Remoto mientras uses la aplicación.

No necesitas instalar .NET, PowerShell, Java, Android Studio ni otras dependencias.
El EXE contiene el servidor, el runtime de Windows y la aplicación Android.

La raíz del repositorio queda limpia: solo contiene `DJRemoto.exe`, este README y
la configuración de Git. El código y los archivos de desarrollo están en
`data\`.

> Si has clonado el repositorio, instala Git LFS o descarga `DJRemoto.exe` directamente
> con el botón **Download raw file**. Un archivo LFS sin descargar aparece como un
> pequeño puntero de texto y no es el ejecutable.

## Instalar la app en Android

1. Conecta el móvil y el PC a la misma red Wi-Fi.
2. Escanea con el móvil el QR que aparece en el navegador.
3. Descarga e instala `DJRemoto.apk`. Es preferible obtenerlo desde una fuente
   de confianza: el navegador no puede autenticar por sí solo el certificado
   autofirmado del PC y mostrará una advertencia de seguridad.
4. Android puede pedir permiso para instalar desde el navegador.
5. Abre DJ Remoto y pulsa **Conectar al PC**.
6. Compara los 64 caracteres de la huella SHA-256 del móvil con los de la página
   de los QR abierta en el PC. Solo si coinciden, confirma y escribe el código
   de 6 cifras que aparece en esa página.
7. Permite las notificaciones para usar los controles multimedia y el volumen en
   segundo plano.

Después del emparejamiento, el móvil recuerda el PC. Si cambias de PC o borras los
datos de la aplicación, tendrás que introducir otro código.

## Qué puedes hacer

- Reproducir, pausar, buscar, avanzar y retroceder.
- Controlar el audio activo de Windows, por ejemplo YouTube en un navegador compatible.
- Ver el elemento multimedia actual que publica Windows.
- Añadir música desde el móvil al PC.
- Buscar unidades, carpetas y archivos de audio del PC.
- Crear y reproducir una cola local.
- Cambiar la salida de audio utilizada por DJ Remoto.
- Controlar el volumen general de Windows.
- Usar los controles de la notificación multimedia de Android.
- Alternar entre tema claro y oscuro según la configuración del sistema.
- Quitar una pista manteniendo pulsada sobre ella y vaciar toda la cola con
  confirmación. Los archivos enviados desde el móvil se eliminan del PC; los
  archivos originales abiertos desde el explorador del PC se conservan.
- Compartir un enlace desde YouTube Music, YouTube, Spotify o SoundCloud con
  DJ Remoto para abrir el mismo contenido en el navegador del PC y controlarlo
  desde la notificación multimedia. También puedes pegar el enlace en la app.
- Capturar el audio interno permitido por Android y transmitirlo al PC. Android
  solicita permisos de audio y captura; YouTube Music u otra app puede bloquear
  su salida si está protegida por DRM, en cuyo caso no se intenta eludir esa
  protección.

## Requisitos

- Windows 10 de 64 bits o Windows 11.
- Android 6.0 o posterior.
- El móvil y el PC deben estar en la misma red local.
- Permite `DJRemoto.exe` únicamente en redes privadas o de confianza en el firewall.

## Datos y música

Si la carpeta que contiene el EXE ya tiene una carpeta `data`, DJ Remoto la utiliza.
Si solo copias el EXE, crea los datos automáticamente en:

```text
%LOCALAPPDATA%\DJRemoto\data
```

`%LOCALAPPDATA%` lo resuelve Windows para el usuario que ejecuta el programa.
La música enviada desde el móvil y la clave de emparejamiento se guardan en la
carpeta de datos seleccionada.
La biblioteca admite MP3, WAV, M4A, AAC, WMA, FLAC, AIF y AIFF, con un máximo
de 200 MB por archivo. La biblioteca está limitada a 5 GB y conserva al menos
1 GB libre en el disco.

## Seguridad

- La primera conexión requiere un código de 6 cifras.
- La página de QR solo muestra el código y la huella cuando se abre desde el
  propio PC; no los muestra a los dispositivos que acceden desde la red.
- Los endpoints de control requieren una clave de acceso.
- El servidor rechaza solicitudes de otras páginas web y direcciones que no sean
  de una red local.
- El APK incluido está compilado como versión de publicación y no es depurable.
- Las canciones y la clave `data\pairing.token` no se incluyen en este repositorio.
- Un móvil emparejado puede explorar las carpetas accesibles al usuario de Windows
  que ejecuta el servidor y controlar su audio. Comparte el código solo con
  dispositivos de confianza y protege los archivos `pairing.token` y
  `server-certificate.pfx`.

El servidor usa HTTPS con un certificado propio generado en cada instalación.
La app verifica su huella en cada conexión; al emparejar es imprescindible
compararla con la página de QR del PC antes de enviar el código. El certificado solo
contiene el nombre genérico DJ Remoto y las referencias genéricas a localhost,
no el nombre ni la dirección de tu equipo. Si se elimina, se generará otro y
habrá que comparar la huella de nuevo.

El navegador mostrará una advertencia porque el certificado es autofirmado;
esa advertencia no verifica que la descarga provenga de tu PC. Utiliza una red
privada de confianza y no abras ni reenvíes el puerto `8766` a Internet.

El APK publicado está firmado con una clave local de depuración, no con una clave
privada de distribución. Para una distribución futura se recomienda generar y
proteger una clave de publicación propia; cambiar de firma puede requerir
desinstalar la versión anterior y borrar sus datos.

Windows normalmente solo publica el elemento multimedia actual. No expone de
forma genérica la lista completa de próximos vídeos de YouTube.

## Solución de problemas

### No aparece el QR

- Comprueba que el PC está conectado a una red.
- Cierra la ventana anterior y vuelve a ejecutar `DJRemoto.exe`.
- Abre manualmente `https://127.0.0.1:8766/` en el PC.

### El móvil no encuentra el PC

- Usa la misma Wi-Fi en ambos dispositivos.
- Desactiva temporalmente el aislamiento de clientes del router para el móvil.
- Comprueba que el firewall permite `DJRemoto.exe` en la red privada.
- Introduce manualmente una de las direcciones `https://...:8766` mostradas en
  la ventana de DJ Remoto.

### Pide emparejar otra vez

- Usa el código de la página de QR del PC. Pulsa **Actualizar código** si ya
  emparejaste otro móvil o hubo varios intentos incorrectos.
- Después de 5 códigos incorrectos debes esperar un minuto.
- Para desconectar todos los móviles, cierra DJ Remoto, elimina
  `%LOCALAPPDATA%\DJRemoto\data\pairing.token` —o el archivo equivalente en una
  carpeta `data` junto al EXE— y vuelve a iniciarlo.

### Los controles multimedia no aparecen

- Acepta el permiso de notificaciones.
- Abre la app una vez después de instalarla.
- Comprueba que HyperOS/MIUI permite iniciar servicios y mostrar la notificación
  de DJ Remoto.

## Compilar el proyecto

### Android

```powershell
cd data\android
.\gradlew.bat assembleRelease
```

El APK se genera en `data\android\app\build\outputs\apk\release\app-release.apk`.

### Windows

Coloca el APK anterior en `data\server\wwwroot\DJRemoto.apk` y publica:

```powershell
cd data\server
dotnet publish .\Appdjremoto.Server.csproj -c Release -o publish
```

El resultado principal es `publish\DJRemoto.exe`. Solo necesitas ese archivo
para distribuir la aplicación.

## Pruebas automáticas

Ejecuta la prueba integral desde PowerShell:

```powershell
.\data\tests\integration.ps1
```

Comprueba el acceso sin emparejar, el bloqueo de orígenes externos, el
emparejamiento, la validación del audio, la transmisión PCM, la eliminación de
pistas y el vaciado de la cola. Para validar Android por separado ejecuta
`assembleRelease lintRelease` dentro de `data\android`.
