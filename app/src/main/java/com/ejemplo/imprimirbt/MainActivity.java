package com.ejemplo.imprimirbt;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Recibe documentos desde el menú "Compartir" (PDF, imágenes o texto)
 * y los imprime en una impresora térmica Bluetooth ESC/POS (58 u 80 mm).
 */
public class MainActivity extends Activity {

    private static final int REQ_PERMISO_BT = 1;
    private static final int REQ_ACTIVAR_BT = 2;
    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private static final int[] ANCHOS_PUNTOS = {384, 576};

    private Spinner spImpresora, spAncho;
    private CheckBox cbCortar;
    private EditText etCopias;
    private Button btImprimir;
    private TextView tvInfo, tvEstado;
    private ImageView ivVista;

    private final List<BluetoothDevice> dispositivos = new ArrayList<>();
    private final List<Uri> uris = new ArrayList<>();
    private String textoCompartido;
    private String tipoIntent;

    private List<Pagina> paginas;      // páginas ya renderizadas
    private int anchoRenderizado = -1; // ancho con el que se renderizaron
    private volatile boolean ocupado = false;
    private SharedPreferences prefs;

    /** Una página lista para imprimir. */
    private static class Pagina {
        final Bitmap bmp;
        final boolean tramado; // true = foto (difuminado), false = documento (umbral nítido)
        Pagina(Bitmap b, boolean t) { bmp = b; tramado = t; }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences("config", MODE_PRIVATE);

        spImpresora = findViewById(R.id.spImpresora);
        spAncho = findViewById(R.id.spAncho);
        cbCortar = findViewById(R.id.cbCortar);
        etCopias = findViewById(R.id.etCopias);
        btImprimir = findViewById(R.id.btImprimir);
        tvInfo = findViewById(R.id.tvInfo);
        tvEstado = findViewById(R.id.tvEstado);
        ivVista = findViewById(R.id.ivVista);

        ArrayAdapter<String> anchos = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item,
                new String[]{"58 mm (384 puntos)", "80 mm (576 puntos)"});
        spAncho.setAdapter(anchos);
        spAncho.setSelection(prefs.getInt("ancho", 0));
        cbCortar.setChecked(prefs.getBoolean("cortar", false));
        spAncho.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                prefs.edit().putInt("ancho", pos).apply();
                generarVistaPrevia();
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });

        findViewById(R.id.btEmparejar).setOnClickListener(v -> {
            try { startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); }
            catch (Exception e) { estado("No se pudo abrir la configuración de Bluetooth"); }
        });
        findViewById(R.id.btActualizar).setOnClickListener(v -> cargarImpresoras());
        btImprimir.setOnClickListener(v -> imprimir());

        leerIntent(getIntent());
        pedirPermisosYCargar();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        leerIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Al volver de la configuración de Bluetooth, refrescar la lista.
        if (tienePermisoBt()) cargarImpresoras();
    }

    // ------------------------------------------------------------------ Intent

    @SuppressWarnings("deprecation")
    private void leerIntent(Intent intent) {
        uris.clear();
        textoCompartido = null;
        paginas = null;
        anchoRenderizado = -1;
        tipoIntent = intent.getType();
        String accion = intent.getAction();

        if (Intent.ACTION_SEND.equals(accion)) {
            Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) uris.add(u);
            else textoCompartido = intent.getStringExtra(Intent.EXTRA_TEXT);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(accion)) {
            ArrayList<Uri> lista = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (lista != null) uris.addAll(lista);
        } else if (Intent.ACTION_VIEW.equals(accion) && intent.getData() != null) {
            uris.add(intent.getData());
        }

        if (uris.isEmpty() && textoCompartido == null) {
            tvInfo.setText("No hay documento.\n\nAbre un PDF, una imagen o un texto en cualquier app, "
                    + "toca Compartir y elige \"Imprimir Bluetooth\".\n\n"
                    + "Puedes usar \"Imprimir prueba\" para comprobar la impresora.");
            btImprimir.setText("Imprimir prueba");
        } else {
            StringBuilder sb = new StringBuilder("Documento: ");
            if (textoCompartido != null) sb.append("texto compartido");
            for (int i = 0; i < uris.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(nombreArchivo(uris.get(i)));
            }
            tvInfo.setText(sb.toString());
            btImprimir.setText("Imprimir");
        }
        generarVistaPrevia();
    }

    private String nombreArchivo(Uri u) {
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null) return n;
            }
        } catch (Exception ignored) {}
        String s = u.getLastPathSegment();
        return s != null ? s : u.toString();
    }

    private String tipoDe(Uri u) {
        String t = getContentResolver().getType(u);
        if (t == null || t.equals("application/octet-stream")) {
            String n = nombreArchivo(u).toLowerCase();
            if (n.endsWith(".pdf")) return "application/pdf";
            if (n.endsWith(".txt")) return "text/plain";
            if (n.matches(".*\\.(png|jpe?g|webp|bmp|gif)$")) return "image/*";
            if (t == null) t = tipoIntent;
        }
        return t != null ? t : "";
    }

    // ------------------------------------------------------------- Bluetooth

    private boolean tienePermisoBt() {
        return Build.VERSION.SDK_INT < 31
                || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    private void pedirPermisosYCargar() {
        if (!tienePermisoBt()) {
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, REQ_PERMISO_BT);
        } else {
            cargarImpresoras();
        }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == REQ_PERMISO_BT) {
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) cargarImpresoras();
            else estado("Sin el permiso de Bluetooth la app no puede ver las impresoras.");
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_ACTIVAR_BT) cargarImpresoras();
    }

    @SuppressWarnings("MissingPermission")
    private void cargarImpresoras() {
        if (!tienePermisoBt()) return;
        BluetoothAdapter bt = BluetoothAdapter.getDefaultAdapter();
        if (bt == null) { estado("Este teléfono no tiene Bluetooth."); return; }
        if (!bt.isEnabled()) {
            estado("Bluetooth está apagado.");
            try { startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ACTIVAR_BT); }
            catch (Exception ignored) {}
            return;
        }
        dispositivos.clear();
        List<String> nombres = new ArrayList<>();
        Set<BluetoothDevice> vinculados = bt.getBondedDevices();
        String ultima = prefs.getString("impresora", "");
        int sel = 0;
        if (vinculados != null) {
            for (BluetoothDevice d : vinculados) {
                if (d.getAddress().equals(ultima)) sel = dispositivos.size();
                dispositivos.add(d);
                String n = d.getName();
                nombres.add((n != null ? n : "Sin nombre") + "  (" + d.getAddress() + ")");
            }
        }
        if (dispositivos.isEmpty()) {
            nombres.add("No hay dispositivos emparejados");
            estado("Empareja la impresora en la configuración de Bluetooth (botón \"Emparejar\"). "
                    + "El PIN suele ser 0000 o 1234.");
        }
        spImpresora.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, nombres));
        spImpresora.setSelection(sel);
    }

    @SuppressWarnings("MissingPermission")
    private BluetoothSocket conectar(BluetoothDevice d) throws IOException {
        try { BluetoothAdapter.getDefaultAdapter().cancelDiscovery(); } catch (Exception ignored) {}
        IOException ultimoError;
        try {
            BluetoothSocket s = d.createRfcommSocketToServiceRecord(SPP_UUID);
            s.connect();
            return s;
        } catch (IOException e) { ultimoError = e; }
        try {
            BluetoothSocket s = d.createInsecureRfcommSocketToServiceRecord(SPP_UUID);
            s.connect();
            return s;
        } catch (IOException e) { ultimoError = e; }
        try { // Último recurso para impresoras chinas que no anuncian SPP correctamente
            Method m = d.getClass().getMethod("createRfcommSocket", int.class);
            BluetoothSocket s = (BluetoothSocket) m.invoke(d, 1);
            s.connect();
            return s;
        } catch (Exception e) {
            throw new IOException("No se pudo conectar: " + ultimoError.getMessage(), e);
        }
    }

    // ----------------------------------------------------------- Renderizado

    private int anchoSeleccionado() {
        int i = spAncho.getSelectedItemPosition();
        return ANCHOS_PUNTOS[i < 0 ? 0 : i];
    }

    private void generarVistaPrevia() {
        if (uris.isEmpty() && textoCompartido == null) { ivVista.setImageDrawable(null); return; }
        final int ancho = anchoSeleccionado();
        estado("Preparando vista previa…");
        new Thread(() -> {
            try {
                List<Pagina> p = renderizarTodo(ancho);
                runOnUiThread(() -> {
                    paginas = p;
                    anchoRenderizado = ancho;
                    if (!p.isEmpty()) ivVista.setImageBitmap(p.get(0).bmp);
                    estado(p.size() + (p.size() == 1 ? " página lista." : " páginas listas.")
                            + " Vista previa de la primera.");
                });
            } catch (Throwable e) {
                runOnUiThread(() -> estado("No se pudo leer el documento: " + e.getMessage()));
            }
        }).start();
    }

    private List<Pagina> renderizarTodo(int ancho) throws IOException {
        List<Pagina> out = new ArrayList<>();
        if (textoCompartido != null) out.add(new Pagina(textoABitmap(textoCompartido, ancho), false));
        int n = 0;
        for (Uri u : uris) {
            String tipo = tipoDe(u);
            if (tipo.equals("application/pdf")) out.addAll(renderizarPdf(u, ancho, n++));
            else if (tipo.startsWith("image/")) out.add(new Pagina(renderizarImagen(u, ancho), true));
            else if (tipo.startsWith("text/")) out.add(new Pagina(textoABitmap(leerTexto(u), ancho), false));
            else throw new IOException("Formato no soportado (" + tipo + "). Exporta el documento a PDF.");
        }
        return out;
    }

    private List<Pagina> renderizarPdf(Uri u, int ancho, int idx) throws IOException {
        File tmp = new File(getCacheDir(), "doc" + idx + ".pdf");
        try (InputStream in = getContentResolver().openInputStream(u);
             OutputStream os = new FileOutputStream(tmp)) {
            if (in == null) throw new IOException("No se pudo abrir el archivo");
            byte[] buf = new byte[16384];
            int r;
            while ((r = in.read(buf)) > 0) os.write(buf, 0, r);
        }
        List<Pagina> out = new ArrayList<>();
        ParcelFileDescriptor pfd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY);
        PdfRenderer pdf = new PdfRenderer(pfd);
        try {
            for (int i = 0; i < pdf.getPageCount(); i++) {
                PdfRenderer.Page p = pdf.openPage(i);
                // Renderizar a mayor resolución, recortar márgenes blancos y luego escalar al papel.
                int w = ancho * 3;
                int h = (int) ((long) w * p.getHeight() / Math.max(1, p.getWidth()));
                Bitmap b = Bitmap.createBitmap(w, Math.max(1, h), Bitmap.Config.ARGB_8888);
                b.eraseColor(Color.WHITE);
                p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                p.close();
                Bitmap recortado = recortarMargenes(b);
                if (recortado != b) b.recycle();
                out.add(new Pagina(escalarAncho(recortado, ancho), false));
            }
        } finally {
            pdf.close();
            pfd.close();
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
        return out;
    }

    private Bitmap renderizarImagen(Uri u, int ancho) throws IOException {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        try (InputStream in = getContentResolver().openInputStream(u)) { BitmapFactory.decodeStream(in, null, o); }
        int muestra = 1;
        while (o.outWidth / (muestra * 2) >= ancho * 2) muestra *= 2;
        o = new BitmapFactory.Options();
        o.inSampleSize = muestra;
        Bitmap b;
        try (InputStream in = getContentResolver().openInputStream(u)) { b = BitmapFactory.decodeStream(in, null, o); }
        if (b == null) throw new IOException("No se pudo leer la imagen");
        // Fondo blanco por si la imagen tiene transparencia.
        Bitmap blanco = Bitmap.createBitmap(b.getWidth(), b.getHeight(), Bitmap.Config.ARGB_8888);
        blanco.eraseColor(Color.WHITE);
        new Canvas(blanco).drawBitmap(b, 0, 0, null);
        b.recycle();
        return escalarAncho(blanco, ancho);
    }

    private String leerTexto(Uri u) throws IOException {
        try (InputStream in = getContentResolver().openInputStream(u)) {
            if (in == null) throw new IOException("No se pudo abrir el archivo");
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /** El texto se dibuja como imagen: así tildes y ñ salen bien en cualquier impresora. */
    @SuppressWarnings("deprecation")
    private Bitmap textoABitmap(String texto, int ancho) {
        TextPaint tp = new TextPaint(TextPaint.ANTI_ALIAS_FLAG);
        tp.setColor(Color.BLACK);
        tp.setTextSize(ancho / 16f);
        StaticLayout sl = new StaticLayout(texto, tp, ancho, Layout.Alignment.ALIGN_NORMAL, 1.0f, 0f, false);
        Bitmap b = Bitmap.createBitmap(ancho, Math.max(1, sl.getHeight()), Bitmap.Config.ARGB_8888);
        b.eraseColor(Color.WHITE);
        sl.draw(new Canvas(b));
        return b;
    }

    private static Bitmap escalarAncho(Bitmap b, int ancho) {
        if (b.getWidth() == ancho) return b;
        int h = Math.max(1, (int) ((long) b.getHeight() * ancho / b.getWidth()));
        Bitmap r = Bitmap.createScaledBitmap(b, ancho, h, true);
        if (r != b) b.recycle();
        return r;
    }

    /** Quita los márgenes blancos de una página para aprovechar el ancho del papel. */
    private static Bitmap recortarMargenes(Bitmap b) {
        int w = b.getWidth(), h = b.getHeight();
        int[] fila = new int[w];
        int arriba = -1, abajo = -1, izq = w, der = -1;
        for (int y = 0; y < h; y++) {
            b.getPixels(fila, 0, w, 0, y, w, 1);
            for (int x = 0; x < w; x++) {
                if (luminancia(fila[x]) < 200) {
                    if (arriba < 0) arriba = y;
                    abajo = y;
                    if (x < izq) izq = x;
                    if (x > der) der = x;
                }
            }
        }
        if (arriba < 0) return b; // página en blanco
        int m = w / 100; // pequeño margen
        izq = Math.max(0, izq - m);
        der = Math.min(w - 1, der + m);
        arriba = Math.max(0, arriba - m);
        abajo = Math.min(h - 1, abajo + m);
        return Bitmap.createBitmap(b, izq, arriba, der - izq + 1, abajo - arriba + 1);
    }

    private static int luminancia(int c) {
        return (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000;
    }

    // ------------------------------------------------------------- Impresión

    private void imprimir() {
        if (ocupado) return;
        if (!tienePermisoBt()) { pedirPermisosYCargar(); return; }
        int pos = spImpresora.getSelectedItemPosition();
        if (dispositivos.isEmpty() || pos < 0 || pos >= dispositivos.size()) {
            estado("Selecciona una impresora emparejada.");
            return;
        }
        final BluetoothDevice dev = dispositivos.get(pos);
        prefs.edit().putString("impresora", dev.getAddress()).putBoolean("cortar", cbCortar.isChecked()).apply();
        final int ancho = anchoSeleccionado();
        final boolean cortar = cbCortar.isChecked();
        int c;
        try { c = Integer.parseInt(etCopias.getText().toString().trim()); } catch (Exception e) { c = 1; }
        final int copias = Math.max(1, Math.min(c, 20));
        final boolean prueba = uris.isEmpty() && textoCompartido == null;

        ocupado = true;
        btImprimir.setEnabled(false);
        estado("Conectando…");
        new Thread(() -> {
            BluetoothSocket s = null;
            try {
                List<Pagina> p;
                if (prueba) {
                    p = new ArrayList<>();
                    p.add(new Pagina(textoABitmap("Prueba de impresión\nImprimir Bluetooth\n"
                            + "Ancho: " + ancho + " puntos\náéíóú ñÑ ¿¡ $ % #\n"
                            + "------------------------------", ancho), false));
                } else if (paginas != null && anchoRenderizado == ancho) {
                    p = paginas;
                } else {
                    p = renderizarTodo(ancho);
                }
                s = conectar(dev);
                OutputStream os = s.getOutputStream();
                os.write(new byte[]{0x1B, 0x40}); // ESC @ : inicializar
                int total = p.size() * copias, hecho = 0;
                for (int k = 0; k < copias; k++) {
                    for (Pagina pg : p) {
                        final int n = ++hecho;
                        runOnUiThread(() -> estado("Imprimiendo página " + n + " de " + total + "…"));
                        enviarImagen(os, pg.bmp, pg.tramado);
                        os.write(new byte[]{0x1B, 0x64, 0x02}); // separar páginas
                    }
                }
                os.write(new byte[]{0x1B, 0x64, 0x04}); // avanzar papel
                if (cortar) os.write(new byte[]{0x1D, 0x56, 0x42, 0x00}); // corte parcial
                os.flush();
                Thread.sleep(1500); // dejar que la impresora reciba todo antes de cerrar
                runOnUiThread(() -> estado("Listo. Impresión enviada."));
            } catch (Throwable e) {
                final String msg = e.getMessage();
                runOnUiThread(() -> estado("Error: " + msg
                        + "\nVerifica que la impresora esté encendida, cerca y que no esté conectada a otro teléfono."));
            } finally {
                if (s != null) try { s.close(); } catch (IOException ignored) {}
                runOnUiThread(() -> { ocupado = false; btImprimir.setEnabled(true); });
            }
        }).start();
    }

    /** Convierte la imagen a blanco y negro y la envía con el comando ESC/POS "GS v 0" por franjas. */
    private static void enviarImagen(OutputStream os, Bitmap b, boolean tramado) throws IOException, InterruptedException {
        int w = b.getWidth(), h = b.getHeight();
        int bytesFila = (w + 7) / 8;
        int[] px = new int[w];
        // Errores de tramado Floyd–Steinberg (fila actual y siguiente)
        int[] errAct = new int[w + 2], errSig = new int[w + 2];
        final int FRANJA = 48;

        for (int y0 = 0; y0 < h; y0 += FRANJA) {
            int filas = Math.min(FRANJA, h - y0);
            byte[] datos = new byte[8 + bytesFila * filas];
            datos[0] = 0x1D; datos[1] = 0x76; datos[2] = 0x30; datos[3] = 0x00;
            datos[4] = (byte) (bytesFila & 0xFF); datos[5] = (byte) ((bytesFila >> 8) & 0xFF);
            datos[6] = (byte) (filas & 0xFF);     datos[7] = (byte) ((filas >> 8) & 0xFF);
            for (int fy = 0; fy < filas; fy++) {
                b.getPixels(px, 0, w, 0, y0 + fy, w, 1);
                for (int x = 0; x < w; x++) {
                    int c = px[x];
                    int gris = luminancia(c);
                    // Píxeles transparentes cuentan como blancos
                    if (Color.alpha(c) < 128) gris = 255;
                    boolean negro;
                    if (tramado) {
                        int v = gris + errAct[x + 1] / 16;
                        negro = v < 128;
                        int e = v - (negro ? 0 : 255);
                        errAct[x + 2] += e * 7;
                        errSig[x] += e * 3;
                        errSig[x + 1] += e * 5;
                        errSig[x + 2] += e;
                    } else {
                        negro = gris < 160;
                    }
                    if (negro) datos[8 + fy * bytesFila + (x >> 3)] |= (byte) (0x80 >> (x & 7));
                }
                if (tramado) {
                    int[] t = errAct; errAct = errSig; errSig = t;
                    java.util.Arrays.fill(errSig, 0);
                }
            }
            os.write(datos);
            os.flush();
            Thread.sleep(25); // evita desbordar el búfer de impresoras económicas
        }
    }

    private void estado(String s) { tvEstado.setText(s); }
}
