# Imprimir Bluetooth (Android)

App que aparece en el menú **Compartir** de Android y envía PDF, imágenes o texto
a una impresora térmica Bluetooth ESC/POS de 58 mm u 80 mm.

## Compilar el APK sin instalar nada (GitHub)
1. Crea un repositorio nuevo en github.com y sube todo el contenido de esta carpeta
   (incluida la carpeta oculta `.github`).
2. Ve a la pestaña **Actions**: la compilación arranca sola (unos 3–5 minutos).
3. Al terminar, abre la ejecución y descarga **ImprimirBluetooth-apk** (un .zip con `app-debug.apk`).

## Compilar con Android Studio
Abre la carpeta con *File > Open*, deja que sincronice y usa *Build > Build APK(s)*.

## Uso
1. Empareja la impresora en Ajustes > Bluetooth (PIN habitual: 0000 o 1234).
2. En cualquier app (Archivos, WhatsApp, Drive, Galería…) toca **Compartir** > **Imprimir Bluetooth**.
3. Elige la impresora y el ancho del papel, revisa la vista previa y toca **Imprimir**.

Formatos: PDF (todas las páginas, con recorte automático de márgenes), imágenes y texto.
Word/Excel: compártelos primero como PDF.
