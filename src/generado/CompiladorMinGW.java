package generado;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Último paso del compilador: usa MinGW (gcc) para convertir el ensamblador generado en un .exe.
 *
 *   programa.s  --(as: ensamblador)-->  programa.o  --(ld: enlazador + leaf_runtime.o + biblioteca de C)-->  programa.exe
 *
 * gcc hace ambos pasos con un solo comando. La biblioteca de apoyo (leaf_runtime.c) viaja junto a las clases
 * del compilador; se compila una sola vez en la carpeta temporal y se reutiliza mientras no cambie.
 *
 * gcc se busca en el PATH. Se puede indicar otra ruta con -Dleaf.gcc=C:\ruta\gcc.exe o la variable LEAF_GCC.
 */
final class CompiladorMinGW {

    private CompiladorMinGW() {}

    /** Resultado de construir el ejecutable. */
    static final class Resultado {
        final boolean exito;
        final File ensamblador;
        final File ejecutable;
        final String mensaje;

        Resultado(boolean exito, File ensamblador, File ejecutable, String mensaje) {
            this.exito = exito;
            this.ensamblador = ensamblador;
            this.ejecutable = ejecutable;
            this.mensaje = mensaje;
        }
    }

    /** Escribe programa.s junto al fuente y genera programa.exe (se sobrescriben en cada compilación). */
    static Resultado construir(File fuente, String ensamblador) {
        String nombre = fuente.getName();
        int punto = nombre.lastIndexOf('.');
        if (punto > 0) nombre = nombre.substring(0, punto);
        File carpeta = fuente.getAbsoluteFile().getParentFile();
        File s = new File(carpeta, nombre + ".s");
        File exe = new File(carpeta, nombre + ".exe");
        return construir(ensamblador, s, exe);
    }

    static Resultado construir(String ensamblador, File s, File exe) {
        try {
            Files.write(s.toPath(), ensamblador.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            return new Resultado(false, s, exe, "No se pudo escribir " + s.getPath() + ": " + e.getMessage());
        }

        String gcc = rutaGcc();
        List<String> extra = opcionesArquitectura(gcc);
        if (extra == null) {
            return new Resultado(false, s, exe, "Aviso: no se encontró gcc (MinGW), así que no se generó el ejecutable. "
                    + "Instálalo y agrega su carpeta bin al PATH, o indica la ruta con -Dleaf.gcc=C:\\MinGW\\bin\\gcc.exe "
                    + "(usa --sin-objeto para compilar solo hasta los cuádruplos).");
        }

        File runtime;
        try {
            runtime = runtimeCompilado(gcc, extra);
        } catch (IOException e) {
            return new Resultado(false, s, exe, e.getMessage());
        }

        List<String> comando = new ArrayList<String>();
        comando.add(gcc);
        comando.addAll(extra);
        // Pila de 16 MB (Windows da 2 MB por defecto) para permitir recursión profunda
        comando.addAll(Arrays.asList(s.getAbsolutePath(), runtime.getAbsolutePath(), "-Wl,--stack,16777216",
                "-o", exe.getAbsolutePath()));
        Salida r = ejecutarComando(comando, s.getAbsoluteFile().getParentFile());
        if (r.codigo != 0) {
            String m = "MinGW no pudo generar el ejecutable:\n" + r.texto.trim();
            if (r.texto.contains("Permission denied")) {
                m += "\n(¿El programa " + exe.getName() + " sigue abierto? Ciérralo y vuelve a compilar.)";
            }
            return new Resultado(false, s, exe, m);
        }
        return new Resultado(true, s, exe, "Ejecutable generado");
    }

    /** Ejecuta el .exe en la misma consola (entrada y salida del usuario). Devuelve su código de salida. */
    static int ejecutar(File exe) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(exe.getAbsolutePath());
        pb.directory(exe.getAbsoluteFile().getParentFile());
        pb.inheritIO();
        return pb.start().waitFor();
    }

    // ----------------------------------------------------------------

    private static String rutaGcc() {
        String r = System.getProperty("leaf.gcc");
        if (r == null || r.isEmpty()) r = System.getenv("LEAF_GCC");
        if (r != null && !r.isEmpty()) return r;
        // Preferir un MinGW de 32 bits (i686): el gcc de 64 bits de MSYS2 (ucrt64/mingw64) no trae
        // las bibliotecas de 32 bits y el enlazado con -m32 falla.
        String[] candidatos = {"C:\\msys64\\mingw32\\bin\\gcc.exe", "C:\\MinGW\\bin\\gcc.exe", "C:\\mingw32\\bin\\gcc.exe"};
        for (String c : candidatos) {
            if (new File(c).isFile()) return c;
        }
        return "gcc";
    }

    /**
     * El código generado es de 32 bits. Con el MinGW clásico (i686) no hace falta nada; si el gcc es de 64 bits
     * (MinGW-w64) se le pide -m32. Devuelve null si gcc no existe.
     */
    private static List<String> opcionesArquitectura(String gcc) {
        Salida r = ejecutarComando(Arrays.asList(gcc, "-dumpmachine"), null);
        if (r.codigo != 0) return null;
        List<String> extra = new ArrayList<String>();
        if (r.texto.contains("x86_64")) extra.add("-m32");
        return extra;
    }

    /** Compila leaf_runtime.c a un .o en la carpeta temporal, solo si no existe o si cambió. */
    private static File runtimeCompilado(String gcc, List<String> extra) throws IOException {
        byte[] fuente;
        try (InputStream in = CompiladorMinGW.class.getResourceAsStream("leaf_runtime.c")) {
            if (in == null) throw new IOException("No se encontró leaf_runtime.c junto a las clases del compilador.");
            fuente = leerTodo(in);
        }
        File carpeta = new File(System.getProperty("java.io.tmpdir"), "leaf-runtime");
        if (!carpeta.isDirectory() && !carpeta.mkdirs()) throw new IOException("No se pudo crear " + carpeta.getPath());
        File c = new File(carpeta, "leaf_runtime.c");
        File o = new File(carpeta, "leaf_runtime.o");

        boolean igual = c.isFile() && o.isFile() && Arrays.equals(Files.readAllBytes(c.toPath()), fuente);
        if (igual) return o;

        Files.write(c.toPath(), fuente);
        List<String> comando = new ArrayList<String>();
        comando.add(gcc);
        comando.addAll(extra);
        comando.addAll(Arrays.asList("-c", "-O1", "-mstackrealign", c.getAbsolutePath(), "-o", o.getAbsolutePath()));
        Salida r = ejecutarComando(comando, carpeta);
        if (r.codigo != 0) {
            o.delete();
            throw new IOException("MinGW no pudo compilar la biblioteca de apoyo:\n" + r.texto.trim());
        }
        return o;
    }

    private static final class Salida {
        final int codigo;
        final String texto;

        Salida(int codigo, String texto) {
            this.codigo = codigo;
            this.texto = texto;
        }
    }

    private static Salida ejecutarComando(List<String> comando, File carpeta) {
        try {
            ProcessBuilder pb = new ProcessBuilder(comando);
            if (carpeta != null) pb.directory(carpeta);
            // gcc necesita su propia carpeta bin en el PATH para encontrar sus DLL (cc1, as, ld)
            File bin = new File(comando.get(0)).getParentFile();
            if (bin != null && bin.isDirectory()) {
                java.util.Map<String, String> env = pb.environment();
                String clave = "PATH";
                for (String k : env.keySet()) if (k.equalsIgnoreCase("PATH")) clave = k;
                String actual = env.get(clave);
                env.put(clave, bin.getAbsolutePath() + File.pathSeparator + (actual == null ? "" : actual));
            }
            pb.redirectErrorStream(true);
            Process p = pb.start();
            byte[] salida = leerTodo(p.getInputStream());
            int codigo = p.waitFor();
            return new Salida(codigo, new String(salida, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return new Salida(-1, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Salida(-1, "interrumpido");
        }
    }

    private static byte[] leerTodo(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        return b.toByteArray();
    }
}
