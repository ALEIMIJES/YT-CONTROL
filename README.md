# YT Lock Controls

App independiente que detecta la sesion multimedia de YouTube Music (oficial o ReVanced) y:

1. Publica su propia notificacion con botones anterior / play-pausa / siguiente (MediaStyle).
2. Opcional (experimental): abre un panel propio encima de la pantalla bloqueada al empezar a reproducir.

## Compilar sin Android Studio (GitHub Actions)

1. Crea un repositorio vacio en GitHub y sube el contenido de esta carpeta (incluida `.github`).
2. Ve a la pestana **Actions** -> **Build APK** -> **Run workflow**.
3. Al terminar, descarga el artefacto `YTLockControls-debug` y descomprime el `app-debug.apk`.
4. Instala el APK en el telefono (permite "instalar apps desconocidas").

## Compilar con Android Studio

Abre la carpeta, deja que sincronice Gradle y ejecuta **Build > Build APK(s)**.

## Configuracion en el telefono

1. Abre la app y pulsa "1. Dar acceso a notificaciones", activa YT Lock Controls.
2. Pulsa "2. Permitir notificaciones" (Android 13+).
3. Pulsa "3. Quitar limite de bateria" y pon la app en "Sin restricciones". En Huawei tambien:
   Ajustes > Bateria > Inicio de aplicaciones > YT Lock Controls > gestionar manualmente
   (inicio automatico, inicio secundario y ejecucion en segundo plano).
4. Reproduce algo en YouTube Music y comprueba "Sesion de musica detectada: SI".
5. Bloquea el telefono y mira si la notificacion de YT Lock Controls muestra los botones.

## Si la notificacion no muestra botones en el bloqueo

Activa "Panel sobre pantalla bloqueada", concede el permiso de pantalla completa y usa
"Probar panel en 10 s". Si el panel aparece, ese camino evita la restriccion de EMUI.

## Version 2: novedades

- La notificacion solo aparece con el telefono bloqueado (opcion para mostrarla tambien desbloqueado).
- Botones de me gusta / no me gusta tomados de las acciones de la sesion de YouTube Music.
- Barra de progreso en la notificacion y botones de adelantar / retroceder 10 s al expandirla.
- El panel sobre el bloqueo incluye un slider real para buscar en la cancion.
- Icono propio: reemplaza `app/src/main/res/drawable-nodpi/icoyt.png` por tu `icoyt.png` (recomendado 512x512).

## Version 3: novedades

- Menu con interruptores: slider / barra de progreso, botones de me gusta y no me gusta.
- Selector de vista: "Regular" (notificacion compacta) y "Dinamica" (portada grande, fondo con el color
  predominante de la portada y controles abajo). En la vista dinamica la notificacion tambien se pinta con
  ese color y, al tocarla, abre el panel a pantalla completa sobre el bloqueo.
- Correccion: el titulo y la portada se actualizan al cambiar de cancion (se aceptan metadatos DISPLAY_* y
  se relee la sesion cada 2 s mientras suena con la pantalla encendida).

## Version 4: novedades

- Vista dinamica con estilo iOS: reloj y fecha, portada grande, fondo difuminado con los colores de la portada y
  tarjeta translucida con titulo, barra de progreso (tiempo transcurrido y restante) y controles.
- Titulo, artista y portada tambien se toman de la notificacion multimedia de la app (YouTube Music), que se
  actualiza siempre al cambiar de pista; la lectura se repite cada 2 s mientras suena con la pantalla encendida.

## v5
- Se elimino la vista "Dinamica".
- Actualizacion de pista por contenido (ya no se queda pegada con canciones anteriores); id de notificacion alterno al cambiar de cancion.
- El control se publica al apagar la pantalla, asi aparece al instante al encender.
- Slider de progreso en rojo.
- Firma fija (`app/ytlock.keystore`) y versionCode automatico: las APK nuevas se instalan como actualizacion
  (la primera vez de esta version hay que desinstalar la anterior, una sola vez).
- Seccion "Diagnostico" en la app con registro copiable.
