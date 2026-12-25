# DJ Remoto / ReproductoRed

Controla desde Android la música y el audio que se reproduce en un PC con Windows.

## Descargar y ejecutar

1. Descarga `DJRemoto.exe` desde la release
   [DJ Remoto 1.0](https://github.com/elmoreno1213-cmd/ReproductoRed/releases/tag/v1.0).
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
3. Descarga e instala `DJRemoto.apk`.
4. Android puede pedir permiso para instalar desde el navegador.
5. Abre DJ Remoto y pulsa **Conectar al PC**.
6. En la primera conexión escribe en el móvil el código de 6 cifras que aparece en
   la ventana del PC.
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

`%LOCALAPPDATA%` lo resuelve Windows para el usuario que ejecuta el programa; el
EXE no contiene nombres de usuario ni rutas personales del equipo donde se compiló.
La música enviada desde el móvil y la clave de emparejamiento se guardan allí.
La biblioteca admite MP3, WAV, M4A, AAC, WMA, FLAC, AIF y AIFF, con un máximo
de 200 MB por archivo. La biblioteca está limitada a 5 GB y conserva al menos
1 GB libre en el disco.

## Seguridad

- La primera conexión requiere un código de 6 cifras.
- Los endpoints de control requieren una clave de acceso.
- El servidor rechaza solicitudes de otras páginas web y direcciones que no sean
  de una red local.
- El APK incluido está compilado como versión de publicación y no es depurable.
- Las canciones y la clave `data\pairing.token` no se incluyen en este repositorio.

El servidor usa HTTP dentro de la red local. No cifrará el tráfico hasta que se
añada HTTPS, por lo que debe usarse únicamente en una Wi-Fi de confianza. No abras
ni reenvíes el puerto `8766` a Internet.

Windows normalmente solo publica el elemento multimedia actual. No expone de
forma genérica la lista completa de próximos vídeos de YouTube.

## Solución de problemas

### No aparece el QR

- Comprueba que el PC está conectado a una red.
- Cierra la ventana anterior y vuelve a ejecutar `DJRemoto.exe`.
- Abre manualmente `http://127.0.0.1:8766/` en el PC.

### El móvil no encuentra el PC

- Usa la misma Wi-Fi en ambos dispositivos.
- Desactiva temporalmente el aislamiento de clientes del router para el móvil.
- Comprueba que el firewall permite `DJRemoto.exe` en la red privada.
- Introduce manualmente una de las direcciones `http://...:8766` mostradas en
  la ventana de DJ Remoto.

### Pide emparejar otra vez

- Usa el código que aparece actualmente en la ventana del PC.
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
