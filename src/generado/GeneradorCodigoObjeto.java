package generado;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import generado.Cuadrupla.Op;

/**
 * Generación de código objeto: traduce la lista de cuádruplos (la optimizada) a ensamblador x86 de 32 bits
 * en sintaxis Intel, que MinGW (gcc) ensambla y enlaza para producir el .exe.
 *
 * Cada cuádruplo se traduce con una plantilla fija y aparece como comentario encima de sus instrucciones,
 * así se puede seguir la tabla de cuádruplos línea por línea en el .s.
 *
 * Decisiones de diseño:
 *  - Sin asignación de registros: todos los valores viven en memoria y cada cuádruplo carga sus operandos
 *    en registros (eax, ecx, edx para enteros; xmm0..xmm2 para decimales), opera y guarda el resultado.
 *  - Cada variable o temporal ocupa una celda de 8 bytes: un decimal usa los 8; un entero, un lógico (0/1),
 *    un texto (puntero a char) o un arreglo (puntero) usan los 4 primeros.
 *  - Las variables globales y los temporales del programa principal van en la sección .bss.
 *    Las variables locales, los parámetros y los temporales de una función van en su marco de pila
 *    (direcciones relativas a ebp); así cada llamada recursiva tiene sus propias copias.
 *  - Decimales con instrucciones SSE2 (movsd, addsd, cvtsi2sd, cvttsd2si...). cvttsd2si trunca hacia cero,
 *    que es la regla de a_entero.
 *  - Llamadas a funciones de Leaf: el llamador reserva 8 bytes por argumento en la pila (el primero en la
 *    dirección más baja, como en cdecl) y los libera al volver. El resultado vuelve en eax o en xmm0 (decimal).
 *  - Lo que sería muy largo en ensamblador (imprimir, leer, arreglos dinámicos, potencias, errores de
 *    ejecución) se llama a la biblioteca de apoyo leaf_runtime.c con la convención cdecl de C.
 *  - ingresar() siempre lee texto; el valor (tipo "?") se convierte al tipo que se necesita donde se usa.
 */
final class GeneradorCodigoObjeto {

    private static final int CELDA = 8;
    private static final int CELDAS_AUXILIARES = 8;

    private final List<Cuadrupla> lista;
    private final Map<String, String> tiposTemporales;
    private final Map<String, Simbolo> simbolos;

    private final StringBuilder codigo = new StringBuilder();
    private final Map<String, String> cadenas = new LinkedHashMap<String, String>();     // contenido -> etiqueta
    private final Map<Long, String> decimales = new LinkedHashMap<Long, String>();       // bits -> etiqueta
    private final Map<String, String> globales = new LinkedHashMap<String, String>();    // nombre -> etiqueta

    /** Por función: nombre -> dirección en su marco ("[ebp-8]", "[ebp+8]"...). */
    private final Map<String, Map<String, String>> marcos = new HashMap<String, Map<String, String>>();
    private final Map<String, Integer> tamanoMarco = new HashMap<String, Integer>();
    private final Map<String, List<String>> parametros = new HashMap<String, List<String>>();
    private final Map<String, String> tipoRetorno = new HashMap<String, String>();

    private Map<String, String> marcoActual = new HashMap<String, String>();
    private String funcionActual = null;
    private final List<String> argumentosPendientes = new ArrayList<String>();
    private int auxiliar = 0;
    private int etiquetasInternas = 0;

    GeneradorCodigoObjeto(List<Cuadrupla> lista, Map<String, String> tiposTemporales, Map<String, Simbolo> simbolos) {
        this.lista = lista;
        this.tiposTemporales = tiposTemporales;
        this.simbolos = simbolos;
    }

    // ================================================================
    //  API
    // ================================================================

    /** Devuelve el programa completo en ensamblador (archivo .s). */
    String generar() {
        analizarFunciones();
        for (Cuadrupla c : lista) traducir(c);

        StringBuilder s = new StringBuilder();
        s.append("# Código objeto generado por el compilador Leaf\n");
        s.append("# Ensamblador x86 de 32 bits, sintaxis Intel. Se ensambla y enlaza con MinGW:\n");
        s.append("#     gcc programa.s leaf_runtime.c -o programa.exe\n");
        s.append("    .intel_syntax noprefix\n\n");
        s.append(seccionDatos());
        s.append(seccionBss());
        s.append("    .text\n");
        s.append("    .globl _main\n");
        s.append(codigo);
        return s.toString();
    }

    // ================================================================
    //  ANÁLISIS PREVIO: funciones, parámetros, locales y globales
    // ================================================================

    private void analizarFunciones() {
        // Tipo de retorno de cada función: el tipo del temporal que recibe su resultado
        for (Cuadrupla c : lista) {
            if (c.op == Op.LLAMA && c.resultado != null) {
                String t = tipo(c.resultado);
                if (!"?".equals(t)) tipoRetorno.put(c.arg1, t);
            }
        }

        String funcion = null;
        List<String> params = null;
        LinkedHashSet<String> locales = null;
        for (Cuadrupla c : lista) {
            if (c.op == Op.FUNC_INICIO) {
                funcion = c.resultado;
                params = new ArrayList<String>();
                locales = new LinkedHashSet<String>();
                continue;
            }
            if (c.op == Op.FUNC_FIN) {
                Map<String, String> marco = new LinkedHashMap<String, String>();
                // Parámetros: el primero en [ebp+8], el segundo en [ebp+16]...  (8 = ebp guardado + dirección de regreso)
                for (int i = 0; i < params.size(); i++) marco.put(params.get(i), "[ebp+" + (8 + CELDA * i) + "]");
                int k = 0;
                for (String nombre : locales) {
                    if (marco.containsKey(nombre)) continue;
                    k++;
                    marco.put(nombre, "[ebp-" + (CELDA * k) + "]");
                }
                marcos.put(funcion, marco);
                tamanoMarco.put(funcion, CELDA * k);
                parametros.put(funcion, params);
                funcion = null;
                continue;
            }
            for (String d : operandosDeDatos(c)) {
                if (funcion != null && (esTemporal(d) || esLocal(d))) {
                    if (c.op == Op.RECIBE) params.add(d);
                    else locales.add(d);
                } else {
                    global(d);
                }
            }
        }
    }

    /** Operandos de una cuádrupla que son datos (variables o temporales), no etiquetas ni nombres de función. */
    private static List<String> operandosDeDatos(Cuadrupla c) {
        List<String> r = new ArrayList<String>();
        switch (c.op) {
            case ETIQUETA: case SALTA: case INICIO: case FIN: case FUNC_INICIO: case FUNC_FIN:
                break;
            case SALTA_FALSO: case SALTA_VERD: case PARAM: case RETORNA: case MUESTRA:
                agregarDato(r, c.arg1);
                break;
            case RECIBE: case LLAMA:
                agregarDato(r, c.resultado);
                break;
            default:
                agregarDato(r, c.arg1);
                agregarDato(r, c.arg2);
                agregarDato(r, c.resultado);
        }
        return r;
    }

    private static void agregarDato(List<String> r, String s) {
        if (esTemporal(s) || esVariable(s)) r.add(s);
    }

    private static boolean esTemporal(String s) {
        return s != null && s.matches("t[0-9]+");
    }

    private static boolean esVariable(String s) {
        return s != null && s.startsWith("$");
    }

    private boolean esLocal(String variable) {
        if (!esVariable(variable)) return false;
        Simbolo s = simbolos.get(variable);
        if (s != null) return !"Global".equals(s.ambito);
        return variable.indexOf('@') >= 0;
    }

    /** Etiqueta de una variable global o de un temporal del programa principal. */
    private String global(String nombre) {
        String e = globales.get(nombre);
        if (e != null) return e;
        String base = esTemporal(nombre) ? "T" + nombre.substring(1)
                : "V_" + nombre.substring(1).replace("#", "_").replace("@", "_en_").replaceAll("[^A-Za-z0-9_]", "_");
        String candidato = base;
        for (int k = 2; globales.containsValue(candidato); k++) candidato = base + "_" + k;
        globales.put(nombre, candidato);
        return candidato;
    }

    // ================================================================
    //  TIPOS Y DIRECCIONES
    // ================================================================

    /** Tipo de un operando: literal, temporal (mapa de tipos) o variable (tabla de símbolos). "?" = ingresar(). */
    private String tipo(String op) {
        if (op == null) return "?";
        String lit = AnalisisCuadruplas.tipoLiteral(op);
        if (lit != null) return lit;
        if (esTemporal(op)) {
            String t = tiposTemporales.get(op);
            return t == null ? "?" : t;
        }
        Simbolo s = simbolos.get(op);
        return (s == null || s.tipo == null) ? "?" : s.tipo;
    }

    private static boolean esDecimal(String tipo) {
        return "decimal".equals(tipo);
    }

    /** Tipo de los elementos de un arreglo ("arreglo:entero" -> "entero"). */
    private static String tipoElemento(String tipoArreglo) {
        if (tipoArreglo != null && tipoArreglo.startsWith("arreglo:")) return tipoArreglo.substring(8);
        return "?";
    }

    /** Dirección en memoria de una variable o temporal: local de la función actual o global. */
    private String dir(String nombre) {
        String d = marcoActual.get(nombre);
        return d != null ? d : "[" + global(nombre) + "]";
    }

    private String dword(String nombre) {
        return "dword ptr " + dir(nombre);
    }

    private String qword(String nombre) {
        return "qword ptr " + dir(nombre);
    }

    private String nuevoAuxiliar() {
        String a = "AUX" + (auxiliar % CELDAS_AUXILIARES);
        auxiliar++;
        return a;
    }

    private String etiquetaInterna() {
        return "LX" + (++etiquetasInternas);
    }

    private static String funcionAsm(String nombre) {
        return "F_" + nombre.replaceAll("[^A-Za-z0-9_]", "_");
    }

    /**
     * Operando listo para usarse como fuente de una instrucción, convertido al tipo que se necesita:
     *  - para "decimal" devuelve un operando de 8 bytes (qword en memoria);
     *  - para lo demás, un operando de 4 bytes: inmediato, dword en memoria o "OFFSET cadena".
     * Si hace falta convertir (entero -> decimal, o el texto de ingresar() a número), emite la conversión
     * y deja el valor en una celda auxiliar.
     */
    private String valor(String op, String tipoDestino) {
        boolean aDecimal = esDecimal(tipoDestino);
        String t = tipo(op);
        String lit = AnalisisCuadruplas.tipoLiteral(op);

        if (lit != null) {
            if (lit.equals("texto")) return "OFFSET " + cadena(textoDeLiteral(op));
            if (lit.equals("logico")) return op.equals("verdadero") ? "1" : "0";
            if (lit.equals("entero")) {
                long v = Long.parseLong(op);
                return aDecimal ? "qword ptr [" + constanteDecimal((double) (int) v) + "]" : String.valueOf((int) v);
            }
            double d = Double.parseDouble(op);
            return aDecimal ? "qword ptr [" + constanteDecimal(d) + "]" : String.valueOf((int) d);
        }

        if (esDecimal(t)) {
            if (aDecimal) return qword(op);
            String a = nuevoAuxiliar();
            linea("cvttsd2si eax, " + qword(op));
            linea("mov dword ptr [" + a + "], eax");
            return "dword ptr [" + a + "]";
        }
        if ("?".equals(t)) {          // texto leído con ingresar(): se convierte según lo que se necesita
            if (aDecimal) {
                String a = nuevoAuxiliar();
                llamarC("_leaf_texto_a_decimal", dword(op));
                linea("fstp qword ptr [" + a + "]");
                return "qword ptr [" + a + "]";
            }
            if ("entero".equals(tipoDestino) || "logico".equals(tipoDestino)) {
                String a = nuevoAuxiliar();
                llamarC("entero".equals(tipoDestino) ? "_leaf_texto_a_entero" : "_leaf_texto_a_logico", dword(op));
                linea("mov dword ptr [" + a + "], eax");
                return "dword ptr [" + a + "]";
            }
            return dword(op);
        }
        if (aDecimal) {               // entero -> decimal
            String a = nuevoAuxiliar();
            linea("cvtsi2sd xmm7, " + dword(op));
            linea("movsd qword ptr [" + a + "], xmm7");
            return "qword ptr [" + a + "]";
        }
        return dword(op);
    }

    /** Guarda en "destino" el valor de "origen" convertido al tipo del destino. */
    private void guardar(String destino, String origen) {
        String td = tipo(destino);
        if ("?".equals(td)) td = tipo(origen);
        if (esDecimal(td)) {
            String v = valor(origen, "decimal");
            linea("movsd xmm0, " + v);
            linea("movsd " + qword(destino) + ", xmm0");
        } else {
            String v = valor(origen, td);
            linea("mov eax, " + v);
            linea("mov " + dword(destino) + ", eax");
        }
    }

    /** Guarda el resultado de una llamada (eax o xmm0) en "destino". */
    private void guardarRetorno(String destino) {
        if (esDecimal(tipo(destino))) linea("movsd " + qword(destino) + ", xmm0");
        else linea("mov " + dword(destino) + ", eax");
    }

    /**
     * Llamada cdecl a la biblioteca de apoyo. Cada argumento es un operando de 4 bytes, o de 8 bytes si empieza
     * con "qword". Se colocan en la pila de izquierda a derecha desde [esp] (el primero en la dirección más baja).
     */
    private void llamarC(String funcion, String... args) {
        int total = 0;
        for (String a : args) total += a.startsWith("qword") ? 8 : 4;
        if (total > 0) linea("sub esp, " + total);
        int pos = 0;
        for (String a : args) {
            if (a.startsWith("qword")) {
                linea("movsd xmm0, " + a);
                linea("movsd qword ptr [esp+" + pos + "], xmm0");
                pos += 8;
            } else {
                linea("mov eax, " + a);
                linea("mov dword ptr [esp+" + pos + "], eax");
                pos += 4;
            }
        }
        linea("call " + funcion);
        if (total > 0) linea("add esp, " + total);
    }

    // ================================================================
    //  TRADUCCIÓN DE CADA CUÁDRUPLA
    // ================================================================

    private void traducir(Cuadrupla c) {
        auxiliar = 0;
        if (c.op != Op.ETIQUETA && c.op != Op.FUNC_INICIO && c.op != Op.INICIO) {
            codigo.append("    # ").append(c.aTexto().replace('\n', ' ')).append('\n');
        }
        switch (c.op) {
            case INICIO:
                funcionActual = null;
                marcoActual = new HashMap<String, String>();
                codigo.append("\n# ---- programa principal ----\n");
                codigo.append("_main:\n");
                linea("push ebp");
                linea("mov ebp, esp");
                linea("call _leaf_inicio");
                break;
            case FIN:
                linea("call _leaf_fin");
                linea("xor eax, eax");
                linea("mov esp, ebp");
                linea("pop ebp");
                linea("ret");
                break;
            case FUNC_INICIO: {
                funcionActual = c.resultado;
                marcoActual = marcos.get(funcionActual);
                if (marcoActual == null) marcoActual = new HashMap<String, String>();
                codigo.append("\n# ---- funcion ").append(funcionActual).append(" ----\n");
                for (Map.Entry<String, String> e : marcoActual.entrySet()) {
                    codigo.append("#   ").append(e.getKey()).append(" -> ").append(e.getValue()).append('\n');
                }
                codigo.append(funcionAsm(funcionActual)).append(":\n");
                linea("push ebp");
                linea("mov ebp, esp");
                int tam = tamanoMarco.containsKey(funcionActual) ? tamanoMarco.get(funcionActual) : 0;
                if (tam > 0) linea("sub esp, " + tam);
                break;
            }
            case FUNC_FIN:
                funcionActual = null;
                marcoActual = new HashMap<String, String>();
                break;
            case RECIBE:
                linea("# el argumento ya está en " + dir(c.resultado));
                break;

            case ETIQUETA:
                codigo.append(c.resultado).append(":\n");
                break;
            case SALTA:
                linea("jmp " + c.resultado);
                break;
            case SALTA_FALSO:
            case SALTA_VERD:
                saltoCondicional(c);
                break;

            case ASIGNA:
                guardar(c.resultado, c.arg1);
                break;
            case A_DECIMAL: {
                String v = valor(c.arg1, "decimal");
                linea("movsd xmm0, " + v);
                linea("movsd " + qword(c.resultado) + ", xmm0");
                break;
            }
            case A_ENTERO: {
                String v = valor(c.arg1, "decimal");
                linea("movsd xmm0, " + v);
                linea("cvttsd2si eax, xmm0");
                linea("mov " + dword(c.resultado) + ", eax");
                break;
            }

            case SUMA: case RESTA: case MULT: case DIV: case MOD: case POT: case RAIZ_N:
                aritmetica(c);
                break;
            case NEG:
                if (esDecimal(tipo(c.resultado))) {
                    String v = valor(c.arg1, "decimal");
                    linea("movsd xmm0, " + v);
                    linea("movsd xmm1, qword ptr [SIGNO]");
                    linea("xorpd xmm0, xmm1");
                    linea("movsd " + qword(c.resultado) + ", xmm0");
                } else {
                    linea("mov eax, " + valor(c.arg1, "entero"));
                    linea("neg eax");
                    linea("mov " + dword(c.resultado) + ", eax");
                }
                break;
            case RAIZ:
                llamarC("_leaf_raiz_cuadrada", valor(c.arg1, "decimal"));
                linea("fstp " + qword(c.resultado));
                break;
            case NO:
                linea("mov eax, " + valor(c.arg1, "logico"));
                linea("xor eax, 1");
                linea("mov " + dword(c.resultado) + ", eax");
                break;

            case IGUAL: case DIFERENTE: case MAYOR: case MENOR: case MAYOR_IGUAL: case MENOR_IGUAL:
                comparacion(c);
                break;

            case PARAM:
                argumentosPendientes.add(c.arg1);
                break;
            case LLAMA:
                llamada(c);
                break;
            case RETORNA:
                retorno(c);
                break;

            case LEE:
                lectura(c);
                break;
            case MUESTRA:
                mostrar(c);
                break;

            case NUEVO_ARR:
                llamarC("_leaf_arreglo_nuevo", valor(c.arg1, "entero"));
                linea("mov " + dword(c.resultado) + ", eax");
                break;
            case ARR_LEE: {
                String te = tipo(c.resultado);
                if ("?".equals(te)) te = tipoElemento(tipo(c.arg1));
                llamarC("_leaf_arreglo_celda", valor(c.arg1, "arreglo"), valor(c.arg2, "entero"));
                if (esDecimal(te)) {
                    linea("movsd xmm0, qword ptr [eax]");
                    linea("movsd " + qword(c.resultado) + ", xmm0");
                } else {
                    linea("mov eax, dword ptr [eax]");
                    linea("mov " + dword(c.resultado) + ", eax");
                }
                break;
            }
            case ARR_ESCRIBE: {
                String te = tipoElemento(tipo(c.resultado));
                if ("?".equals(te)) te = tipo(c.arg1);
                String v = valor(c.arg1, te);
                llamarC("_leaf_arreglo_celda", valor(c.resultado, "arreglo"), valor(c.arg2, "entero"));
                guardarEnCelda(v, te);
                break;
            }
            case AGREGAR: {
                String te = tipoElemento(tipo(c.arg1));
                if ("?".equals(te)) te = tipo(c.arg2);
                String v = valor(c.arg2, te);
                llamarC("_leaf_arreglo_agregar", valor(c.arg1, "arreglo"));
                guardarEnCelda(v, te);
                break;
            }
            case QUITAR:
                llamarC("_leaf_arreglo_quitar", valor(c.arg1, "arreglo"), valor(c.arg2, "entero"));
                break;
            case LONGITUD:
                llamarC("_leaf_arreglo_longitud", valor(c.arg1, "arreglo"));
                linea("mov " + dword(c.resultado) + ", eax");
                break;

            default:
                throw new IllegalStateException("operación no soportada por el código objeto: " + c.op.simbolo);
        }
    }

    /** eax tiene la dirección de la celda del arreglo; guarda ahí el valor ya preparado. */
    private void guardarEnCelda(String v, String tipoElemento) {
        if (esDecimal(tipoElemento)) {
            linea("movsd xmm0, " + v);
            linea("movsd qword ptr [eax], xmm0");
        } else {
            linea("mov ecx, " + v);
            linea("mov dword ptr [eax], ecx");
        }
    }

    private void saltoCondicional(Cuadrupla c) {
        boolean saltaSiVerdadero = c.op == Op.SALTA_VERD;
        if ("verdadero".equals(c.arg1) || "falso".equals(c.arg1)) {
            // Condición ya resuelta al compilar (plegado): salto fijo o ninguno
            boolean valor = "verdadero".equals(c.arg1);
            if (valor == saltaSiVerdadero) linea("jmp " + c.resultado);
            else linea("# la condición nunca salta");
            return;
        }
        String v = valor(c.arg1, "logico");
        if (v.startsWith("dword")) {
            linea("cmp " + v + ", 0");
        } else {
            linea("mov eax, " + v);
            linea("test eax, eax");
        }
        linea((saltaSiVerdadero ? "jne " : "je ") + c.resultado);
    }

    private void aritmetica(Cuadrupla c) {
        String tr = tipo(c.resultado);
        if (!esDecimal(tr) && !"entero".equals(tr)) {
            tr = (esDecimal(tipo(c.arg1)) || esDecimal(tipo(c.arg2)) || c.op == Op.DIV) ? "decimal" : "entero";
        }
        if (esDecimal(tr)) {
            String a = valor(c.arg1, "decimal");
            String b = valor(c.arg2, "decimal");
            switch (c.op) {
                case MOD:
                    llamarC("_leaf_modulo_decimal", a, b);
                    linea("fstp " + qword(c.resultado));
                    return;
                case POT:
                    llamarC("_leaf_potencia_decimal", a, b);
                    linea("fstp " + qword(c.resultado));
                    return;
                case RAIZ_N:
                    llamarC("_leaf_raiz_n", a, b);
                    linea("fstp " + qword(c.resultado));
                    return;
                default:
                    break;
            }
            linea("movsd xmm0, " + a);
            linea("movsd xmm1, " + b);
            String instr;
            switch (c.op) {
                case SUMA:  instr = "addsd"; break;
                case RESTA: instr = "subsd"; break;
                case MULT:  instr = "mulsd"; break;
                default: {  // DIV: revisa la división entre cero
                    instr = "divsd";
                    String ok = etiquetaInterna();
                    linea("xorpd xmm2, xmm2");
                    linea("ucomisd xmm1, xmm2");
                    linea("jne " + ok);
                    linea("call _leaf_error_division");
                    codigo.append(ok).append(":\n");
                }
            }
            linea(instr + " xmm0, xmm1");
            linea("movsd " + qword(c.resultado) + ", xmm0");
            return;
        }

        String a = valor(c.arg1, "entero");
        String b = valor(c.arg2, "entero");
        switch (c.op) {
            case SUMA:
                linea("mov eax, " + a);
                linea("add eax, " + b);
                break;
            case RESTA:
                linea("mov eax, " + a);
                linea("sub eax, " + b);
                break;
            case MULT:
                linea("mov eax, " + a);
                linea("imul eax, " + b);
                break;
            case MOD: {
                // eax % ecx con idiv (el residuo queda en edx); revisa el cero y el caso -2147483648 % -1
                String ok = etiquetaInterna(), divide = etiquetaInterna(), fin = etiquetaInterna();
                linea("mov eax, " + a);
                linea("mov ecx, " + b);
                linea("test ecx, ecx");
                linea("jne " + ok);
                linea("call _leaf_error_modulo");
                codigo.append(ok).append(":\n");
                linea("cmp ecx, -1");
                linea("jne " + divide);
                linea("xor edx, edx");
                linea("jmp " + fin);
                codigo.append(divide).append(":\n");
                linea("cdq");
                linea("idiv ecx");
                codigo.append(fin).append(":\n");
                linea("mov eax, edx");
                break;
            }
            case POT:
                llamarC("_leaf_potencia_entera", a, b);
                break;
            case RAIZ_N:
                llamarC("_leaf_raiz_n_entera", a, b);
                break;
            default:
                throw new IllegalStateException("división entera sin conversión a decimal");
        }
        linea("mov " + dword(c.resultado) + ", eax");
    }

    private void comparacion(Cuadrupla c) {
        String ta = tipo(c.arg1), tb = tipo(c.arg2);
        if ("?".equals(ta) && !"?".equals(tb)) ta = tb;
        if ("?".equals(tb) && !"?".equals(ta)) tb = ta;
        if ("?".equals(ta)) { ta = "texto"; tb = "texto"; }

        String set;
        if (esDecimal(ta) || esDecimal(tb)) {
            String a = valor(c.arg1, "decimal");
            String b = valor(c.arg2, "decimal");
            linea("movsd xmm0, " + a);
            linea("ucomisd xmm0, " + b);
            switch (c.op) {        // ucomisd deja las banderas como una comparación sin signo
                case IGUAL:       set = "sete"; break;
                case DIFERENTE:   set = "setne"; break;
                case MAYOR:       set = "seta"; break;
                case MENOR:       set = "setb"; break;
                case MAYOR_IGUAL: set = "setae"; break;
                default:          set = "setbe";
            }
        } else {
            if ("texto".equals(ta)) {
                llamarC("_leaf_comparar_texto", valor(c.arg1, "texto"), valor(c.arg2, "texto"));
                linea("cmp eax, 0");
            } else {
                String a = valor(c.arg1, ta);
                String b = valor(c.arg2, tb);
                linea("mov eax, " + a);
                linea("cmp eax, " + b);
            }
            switch (c.op) {
                case IGUAL:       set = "sete"; break;
                case DIFERENTE:   set = "setne"; break;
                case MAYOR:       set = "setg"; break;
                case MENOR:       set = "setl"; break;
                case MAYOR_IGUAL: set = "setge"; break;
                default:          set = "setle";
            }
        }
        linea(set + " al");
        linea("movzx eax, al");
        linea("mov " + dword(c.resultado) + ", eax");
    }

    private void llamada(Cuadrupla c) {
        String funcion = c.arg1;
        List<String> formales = parametros.get(funcion);
        int n = argumentosPendientes.size();
        if (n > 0) linea("sub esp, " + (CELDA * n));
        for (int i = 0; i < n; i++) {
            String arg = argumentosPendientes.get(i);
            String tipoParam = (formales != null && i < formales.size()) ? tipo(formales.get(i)) : tipo(arg);
            String pos = "[esp+" + (CELDA * i) + "]";
            if (esDecimal(tipoParam)) {
                linea("movsd xmm0, " + valor(arg, "decimal"));
                linea("movsd qword ptr " + pos + ", xmm0");
            } else {
                linea("mov eax, " + valor(arg, tipoParam));
                linea("mov dword ptr " + pos + ", eax");
            }
        }
        argumentosPendientes.clear();
        linea("call " + funcionAsm(funcion));
        if (n > 0) linea("add esp, " + (CELDA * n));
        if (c.resultado != null) guardarRetorno(c.resultado);
    }

    private void retorno(Cuadrupla c) {
        if (c.arg1 != null) {
            String tr = funcionActual != null ? tipoRetorno.get(funcionActual) : null;
            if (tr == null) tr = tipo(c.arg1);
            if (esDecimal(tr)) linea("movsd xmm0, " + valor(c.arg1, "decimal"));
            else linea("mov eax, " + valor(c.arg1, tr));
        }
        linea("mov esp, ebp");
        linea("pop ebp");
        linea("ret");
    }

    private void lectura(Cuadrupla c) {
        llamarC("_leaf_leer", c.arg1 != null ? valor(c.arg1, "texto") : "0");
        if (c.resultado == null) return;
        String td = tipo(c.resultado);
        if ("entero".equals(td) || "logico".equals(td)) {
            linea("push eax");
            linea("call " + ("entero".equals(td) ? "_leaf_texto_a_entero" : "_leaf_texto_a_logico"));
            linea("add esp, 4");
            linea("mov " + dword(c.resultado) + ", eax");
        } else if (esDecimal(td)) {
            linea("push eax");
            linea("call _leaf_texto_a_decimal");
            linea("add esp, 4");
            linea("fstp " + qword(c.resultado));
        } else {
            linea("mov " + dword(c.resultado) + ", eax");
        }
    }

    private void mostrar(Cuadrupla c) {
        String t = tipo(c.arg1);
        if (esDecimal(t)) {
            llamarC("_leaf_mostrar_decimal", valor(c.arg1, "decimal"));
        } else if ("entero".equals(t)) {
            llamarC("_leaf_mostrar_entero", valor(c.arg1, "entero"));
        } else if ("logico".equals(t)) {
            llamarC("_leaf_mostrar_logico", valor(c.arg1, "logico"));
        } else if (t.startsWith("arreglo")) {
            String elem = tipoElemento(t);
            if ("?".equals(elem)) elem = "entero";
            llamarC("_leaf_mostrar_arreglo", valor(c.arg1, "arreglo"), "OFFSET " + cadena(elem));
        } else {
            llamarC("_leaf_mostrar_texto", valor(c.arg1, "texto"));
        }
        if (Cuadrupla.FIN_MOSTRAR.equals(c.arg2)) linea("call _leaf_salto_linea");
    }

    // ================================================================
    //  DATOS
    // ================================================================

    private void linea(String instruccion) {
        codigo.append("    ").append(instruccion).append('\n');
    }

    /** Contenido real de un literal de texto de Leaf: quita las comillas y resuelve \n, \t, \r, \", \\ y \0. */
    private static String textoDeLiteral(String literal) {
        String s = literal.substring(1, literal.length() - 1);
        StringBuilder r = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\\' && i + 1 < s.length()) {
                char sig = s.charAt(++i);
                switch (sig) {
                    case 'n': r.append('\n'); break;
                    case 't': r.append('\t'); break;
                    case 'r': r.append('\r'); break;
                    case '0': r.append('\0'); break;
                    default:  r.append(sig);
                }
            } else {
                r.append(ch);
            }
        }
        return r.toString();
    }

    private String cadena(String contenido) {
        String e = cadenas.get(contenido);
        if (e == null) {
            e = "S" + (cadenas.size() + 1);
            cadenas.put(contenido, e);
        }
        return e;
    }

    private String constanteDecimal(double d) {
        long bits = Double.doubleToRawLongBits(d);
        String e = decimales.get(bits);
        if (e == null) {
            e = "D" + (decimales.size() + 1);
            decimales.put(bits, e);
        }
        return e;
    }

    /** Texto en UTF-8 para .ascii: lo imprimible tal cual y lo demás (acentos, saltos) en octal. */
    private static String escaparAsm(String s) {
        StringBuilder r = new StringBuilder();
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            int v = b & 0xFF;
            if (v >= 32 && v < 127 && v != '"' && v != '\\') r.append((char) v);
            else r.append(String.format("\\%03o", v));
        }
        return r.toString();
    }

    private String seccionDatos() {
        StringBuilder s = new StringBuilder();
        s.append("    .data\n");
        s.append("    .balign 8\n");
        s.append("SIGNO: .quad 0x8000000000000000        # máscara del signo (negar un decimal)\n");
        for (Map.Entry<Long, String> e : decimales.entrySet()) {
            double d = Double.longBitsToDouble(e.getKey());
            s.append(e.getValue()).append(": .quad 0x").append(String.format("%016X", e.getKey()))
                    .append("        # ").append(d).append('\n');
        }
        for (Map.Entry<String, String> e : cadenas.entrySet()) {
            s.append(e.getValue()).append(": .asciz \"").append(escaparAsm(e.getKey())).append("\"\n");
        }
        s.append('\n');
        return s.toString();
    }

    private String seccionBss() {
        StringBuilder s = new StringBuilder();
        s.append("    .bss\n");
        s.append("    .balign 8\n");
        s.append("# Variables globales y temporales del programa principal (8 bytes cada una)\n");
        for (Map.Entry<String, String> e : globales.entrySet()) {
            s.append(e.getValue()).append(": .space 8        # ").append(e.getKey())
                    .append(" (").append(tipo(e.getKey())).append(")\n");
        }
        s.append("# Celdas auxiliares para conversiones dentro de una misma cuádrupla\n");
        for (int i = 0; i < CELDAS_AUXILIARES; i++) s.append("AUX").append(i).append(": .space 8\n");
        s.append('\n');
        return s.toString();
    }
}
