package generado;

import generado.Cuadrupla.Op;

/**
 * Calcula, en tiempo de compilación, una operación cuyos operandos son literales, con las mismas
 * reglas de tipos que el análisis semántico de Leaf:
 *   - entero (op) entero da entero (aritmética de 32 bits, como el tamaño de 4 bytes de la tabla de símbolos);
 *   - si interviene un decimal, o la operación es "/", el resultado es decimal;
 *   - las comparaciones dan verdadero / falso; a_entero trunca hacia cero.
 *
 * Los decimales se calculan con double (IEEE 754 de 64 bits), EXACTAMENTE como los calcula el programa al
 * ejecutarse (instrucciones SSE2 del código objeto). Así optimizar nunca cambia el resultado: 0.1 + 0.2 da
 * 0.30000000000000004, igual que en Java, C o Python (que también pliegan constantes con double).
 *
 * Devuelve null cuando no es seguro calcularla y la instrucción se deja igual: división o módulo entre cero,
 * potencia de enteros con exponente negativo, raíz de un negativo, raíz enésima entre enteros, y potencia o
 * raíz enésima con decimales (pow de Java y el de la biblioteca de C pueden diferir en el último bit).
 */
final class EvaluadorConstantes {

    private EvaluadorConstantes() {}

    /** Resultado (como literal) de aplicar op a los literales a y b (b puede ser null), o null. */
    static String evaluar(Op op, String a, String b) {
        try {
            switch (op) {
                case SUMA: case RESTA: case MULT: case DIV: case MOD: case POT: case RAIZ_N:
                    return aritmetica(op, a, b);
                case IGUAL: case DIFERENTE: case MAYOR: case MENOR: case MAYOR_IGUAL: case MENOR_IGUAL:
                    return comparacion(op, a, b);
                case NEG:       return negacion(a);
                case RAIZ:      return raizCuadrada(a);
                case NO:        return "logico".equals(tipo(a)) ? logico(!a.equals("verdadero")) : null;
                case A_DECIMAL: return esNumero(a) ? decimal(numero(a)) : null;
                case A_ENTERO:  return esNumero(a) ? truncar(numero(a)) : null;
                default:        return null;
            }
        } catch (ArithmeticException | NumberFormatException e) {
            return null;
        }
    }

    /** ¿Es una operación que se puede calcular si sus operandos son constantes? */
    static boolean esCalculable(Op op) {
        switch (op) {
            case SUMA: case RESTA: case MULT: case DIV: case MOD: case POT: case RAIZ_N:
            case IGUAL: case DIFERENTE: case MAYOR: case MENOR: case MAYOR_IGUAL: case MENOR_IGUAL:
            case NEG: case RAIZ: case NO: case A_DECIMAL: case A_ENTERO:
                return true;
            default:
                return false;
        }
    }

    // ----------------------------------------------------------------

    private static String aritmetica(Op op, String a, String b) {
        if (!esNumero(a) || !esNumero(b)) return null;
        boolean enteros = "entero".equals(tipo(a)) && "entero".equals(tipo(b));

        if (enteros && op != Op.DIV) {
            int x = Integer.parseInt(a), y = Integer.parseInt(b);
            switch (op) {
                case SUMA:  return String.valueOf(x + y);
                case RESTA: return String.valueOf(x - y);
                case MULT:  return String.valueOf(x * y);
                case MOD:   return y == 0 ? null : String.valueOf(x % y);
                case POT:   return y < 0 ? null : String.valueOf(potenciaEntera(x, y));
                default:    return null;   // RAIZ_N entre enteros: su resultado no es exacto, no se calcula
            }
        }

        double x = numero(a), y = numero(b);
        switch (op) {
            case SUMA:  return decimal(x + y);
            case RESTA: return decimal(x - y);
            case MULT:  return decimal(x * y);
            case DIV:   return y == 0 ? null : decimal(x / y);
            case MOD:   return y == 0 ? null : decimal(x % y);   // % de double = fmod de C (exacto en ambos)
            default:    return null;   // POT y RAIZ_N con decimales: se calculan al ejecutar
        }
    }

    private static String comparacion(Op op, String a, String b) {
        if (esNumero(a) && esNumero(b)) {
            // Entero contra entero se compara como entero; si hay un decimal, como double (igual que el .exe)
            boolean enteros = "entero".equals(tipo(a)) && "entero".equals(tipo(b));
            double x = numero(a), y = numero(b);
            int c = enteros ? Integer.compare(Integer.parseInt(a), Integer.parseInt(b)) : (x < y ? -1 : (x > y ? 1 : 0));
            switch (op) {
                case IGUAL:       return logico(c == 0);
                case DIFERENTE:   return logico(c != 0);
                case MAYOR:       return logico(c > 0);
                case MENOR:       return logico(c < 0);
                case MAYOR_IGUAL: return logico(c >= 0);
                case MENOR_IGUAL: return logico(c <= 0);
                default:          return null;
            }
        }
        if ("logico".equals(tipo(a)) && "logico".equals(tipo(b))) {
            if (op == Op.IGUAL) return logico(a.equals(b));
            if (op == Op.DIFERENTE) return logico(!a.equals(b));
        }
        return null;   // textos: no se comparan en compilación
    }

    private static String negacion(String a) {
        if ("entero".equals(tipo(a))) return String.valueOf(-Integer.parseInt(a));
        if ("decimal".equals(tipo(a))) return decimal(-numero(a));
        return null;
    }

    private static String raizCuadrada(String a) {
        if (!esNumero(a)) return null;
        double v = numero(a);
        return v < 0 ? null : decimal(Math.sqrt(v));   // sqrt es exacta (IEEE) en Java y en el procesador
    }

    /** a_entero: trunca hacia cero; si no cabe en 32 bits se deja para la ejecución. */
    private static String truncar(double v) {
        if (Double.isNaN(v) || v <= -2147483649.0 || v >= 2147483648.0) return null;
        return String.valueOf((int) v);
    }

    private static int potenciaEntera(int base, int exponente) {
        int resultado = 1;
        int b = base;
        int e = exponente;
        while (e > 0) {
            if ((e & 1) == 1) resultado *= b;
            b *= b;
            e >>= 1;
        }
        return resultado;
    }

    // ----------------------------------------------------------------

    private static String tipo(String literal) {
        return AnalisisCuadruplas.tipoLiteral(literal);
    }

    private static boolean esNumero(String literal) {
        String t = tipo(literal);
        return "entero".equals(t) || "decimal".equals(t);
    }

    private static double numero(String literal) {
        return Double.parseDouble(literal);
    }

    private static String logico(boolean v) {
        return v ? "verdadero" : "falso";
    }

    /**
     * Literal decimal con el formato de Java (Double.toString): el menor número de dígitos que vuelve a dar
     * exactamente el mismo double (4.0, 0.30000000000000004, 1.0E7). Infinito no se pliega.
     */
    static String decimal(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return null;
        return Double.toString(v);
    }
}
