/*
 * Biblioteca de apoyo (runtime) de Leaf.
 *
 * El compilador Leaf genera ensamblador x86 de 32 bits (sintaxis Intel) con toda la lógica del programa:
 * operaciones, comparaciones, saltos, ciclos y llamadas a funciones. Este archivo solo aporta lo que
 * sería muy largo de escribir en ensamblador, igual que la biblioteca de C en un compilador real:
 *   - imprimir valores con el formato de Leaf (decimales, lógicos, arreglos);
 *   - leer lo que escribe el usuario y convertirlo al tipo del destino;
 *   - arreglos que crecen y se encogen (agregar / quitar);
 *   - potencias y raíces;
 *   - errores de ejecución con mensaje en español.
 *
 * MinGW lo compila y lo enlaza junto con el código generado: gcc programa.s leaf_runtime.c -o programa.exe
 * Convención de llamada: cdecl (argumentos en la pila, de derecha a izquierda; entero/puntero de
 * retorno en eax y decimal de retorno en st(0)).
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <limits.h>
#include <errno.h>
#include <windows.h>

/* Un arreglo de Leaf: cada elemento ocupa 8 bytes (cabe un decimal, un entero, un lógico o un puntero). */
typedef struct {
    int longitud;
    int capacidad;
    unsigned char *datos;
} LeafArreglo;

/* ------------------------------------------------------------------ */
/*  Inicio, fin y errores                                              */
/* ------------------------------------------------------------------ */

/* Codificación que tenía la consola antes de empezar (0 = sin consola) */
static UINT pagina_salida_original = 0;
static UINT pagina_entrada_original = 0;

/* Deja la consola como estaba: el cambio a UTF-8 no se deshace solo al terminar el programa */
static void restaurar_consola(void) {
    fflush(stdout);
    if (pagina_salida_original != 0) SetConsoleOutputCP(pagina_salida_original);
    if (pagina_entrada_original != 0) SetConsoleCP(pagina_entrada_original);
}

void leaf_inicio(void) {
    /* Los textos de Leaf están en UTF-8 (acentos, ñ) */
    pagina_salida_original = GetConsoleOutputCP();
    pagina_entrada_original = GetConsoleCP();
    SetConsoleOutputCP(CP_UTF8);
    SetConsoleCP(CP_UTF8);
    atexit(restaurar_consola);   /* también se ejecuta al terminar por un error de ejecución (exit) */
}

void leaf_fin(void) {
    fflush(stdout);
}

static void error_ejecucion(const char *mensaje) {
    fflush(stdout);
    printf("\nError de ejecución: %s\n", mensaje);
    fflush(stdout);
    exit(1);
}

void leaf_error_division(void) {
    error_ejecucion("división entre cero.");
}

void leaf_error_modulo(void) {
    error_ejecucion("módulo entre cero.");
}

/* ------------------------------------------------------------------ */
/*  Mostrar                                                            */
/* ------------------------------------------------------------------ */

void leaf_mostrar_entero(int valor) {
    printf("%d", valor);
}

void leaf_mostrar_logico(int valor) {
    fputs(valor ? "verdadero" : "falso", stdout);
}

void leaf_mostrar_texto(const char *valor) {
    if (valor != NULL) fputs(valor, stdout);
}

void leaf_salto_linea(void) {
    putchar('\n');
}

/*
 * Escribe un decimal con el mismo formato que Java (Double.toString), que es el que usa la tabla
 * de cuádruplos: 3.5, 116.0, 0.001, 1.0E7, 1.0E-4...
 * Se busca la menor cantidad de dígitos que vuelve a dar exactamente el mismo número.
 */
static void decimal_a_texto(double x, char *salida) {
    char buf[64], digitos[32];
    int precision, exponente, n, i, j;
    char *e;

    if (x != x) { strcpy(salida, "NaN"); return; }
    if (x == HUGE_VAL) { strcpy(salida, "Infinity"); return; }
    if (x == -HUGE_VAL) { strcpy(salida, "-Infinity"); return; }
    if (x == 0.0) { strcpy(salida, (1.0 / x < 0) ? "-0.0" : "0.0"); return; }

    for (precision = 1; precision <= 17; precision++) {
        sprintf(buf, "%.*e", precision - 1, x);
        if (strtod(buf, NULL) == x) break;
    }
    /* buf = [-]d.ddde[+-]xxx */
    e = strchr(buf, 'e');
    exponente = atoi(e + 1);
    n = 0;
    for (i = 0; buf + i < e; i++) {
        if (buf[i] >= '0' && buf[i] <= '9') digitos[n++] = buf[i];
    }
    digitos[n] = '\0';
    while (n > 1 && digitos[n - 1] == '0') digitos[--n] = '\0';   /* ceros finales sobrantes */

    j = 0;
    if (x < 0) salida[j++] = '-';
    if (fabs(x) >= 1e-3 && fabs(x) < 1e7) {
        if (exponente >= 0) {
            for (i = 0; i <= exponente; i++) salida[j++] = (i < n) ? digitos[i] : '0';
            salida[j++] = '.';
            if (n > exponente + 1) {
                for (i = exponente + 1; i < n; i++) salida[j++] = digitos[i];
            } else {
                salida[j++] = '0';
            }
        } else {
            salida[j++] = '0';
            salida[j++] = '.';
            for (i = 0; i < -exponente - 1; i++) salida[j++] = '0';
            for (i = 0; i < n; i++) salida[j++] = digitos[i];
        }
        salida[j] = '\0';
    } else {
        salida[j++] = digitos[0];
        salida[j++] = '.';
        if (n > 1) {
            for (i = 1; i < n; i++) salida[j++] = digitos[i];
        } else {
            salida[j++] = '0';
        }
        sprintf(salida + j, "E%d", exponente);
    }
}

void leaf_mostrar_decimal(double valor) {
    char texto[64];
    decimal_a_texto(valor, texto);
    fputs(texto, stdout);
}

/* tipo = tipo de los elementos: "entero", "decimal", "logico", "texto" o "arreglo:..." */
void leaf_mostrar_arreglo(LeafArreglo *arreglo, const char *tipo) {
    int i;
    if (arreglo == NULL) { fputs("[]", stdout); return; }
    putchar('[');
    for (i = 0; i < arreglo->longitud; i++) {
        unsigned char *celda = arreglo->datos + 8 * i;
        if (i > 0) fputs(", ", stdout);
        if (strcmp(tipo, "decimal") == 0) leaf_mostrar_decimal(*(double *) celda);
        else if (strcmp(tipo, "logico") == 0) leaf_mostrar_logico(*(int *) celda);
        else if (strcmp(tipo, "texto") == 0) leaf_mostrar_texto(*(char **) celda);
        else if (strncmp(tipo, "arreglo:", 8) == 0) leaf_mostrar_arreglo(*(LeafArreglo **) celda, tipo + 8);
        else leaf_mostrar_entero(*(int *) celda);
    }
    putchar(']');
}

/* ------------------------------------------------------------------ */
/*  Ingresar: siempre se lee como texto; se convierte al usarlo        */
/* ------------------------------------------------------------------ */

char *leaf_leer(const char *mensaje) {
    size_t capacidad = 64, largo = 0;
    char *linea = (char *) malloc(capacidad);
    int c;

    if (mensaje != NULL) fputs(mensaje, stdout);
    fflush(stdout);

    while ((c = getchar()) != EOF && c != '\n') {
        if (largo + 1 >= capacidad) {
            capacidad *= 2;
            linea = (char *) realloc(linea, capacidad);
        }
        linea[largo++] = (char) c;
    }
    if (largo > 0 && linea[largo - 1] == '\r') largo--;
    linea[largo] = '\0';
    return linea;
}

static const char *saltar_espacios(const char *s) {
    while (*s == ' ' || *s == '\t') s++;
    return s;
}

static int solo_espacios(const char *s) {
    return *saltar_espacios(s) == '\0';
}

static void error_conversion(const char *tipo, const char *texto) {
    char mensaje[512];
    sprintf(mensaje, "se esperaba un valor %s, pero se ingresó \"%.400s\".", tipo, texto == NULL ? "" : texto);
    error_ejecucion(mensaje);
}

int leaf_texto_a_entero(const char *texto) {
    char *fin;
    long valor;
    const char *s = (texto == NULL) ? "" : saltar_espacios(texto);
    errno = 0;
    valor = strtol(s, &fin, 10);
    if (fin == s || !solo_espacios(fin) || errno == ERANGE) error_conversion("entero", texto);
    return (int) valor;
}

double leaf_texto_a_decimal(const char *texto) {
    char *fin;
    double valor;
    const char *s = (texto == NULL) ? "" : saltar_espacios(texto);
    valor = strtod(s, &fin);
    if (fin == s || !solo_espacios(fin)) error_conversion("decimal", texto);
    return valor;
}

int leaf_texto_a_logico(const char *texto) {
    const char *s = (texto == NULL) ? "" : saltar_espacios(texto);
    if (strncmp(s, "verdadero", 9) == 0 && solo_espacios(s + 9)) return 1;
    if (strncmp(s, "falso", 5) == 0 && solo_espacios(s + 5)) return 0;
    error_conversion("lógico (verdadero o falso)", texto);
    return 0;
}

/* ------------------------------------------------------------------ */
/*  Textos                                                             */
/* ------------------------------------------------------------------ */

/* Compara dos textos: negativo, cero o positivo (como strcmp) */
int leaf_comparar_texto(const char *a, const char *b) {
    int r = strcmp(a == NULL ? "" : a, b == NULL ? "" : b);
    return (r > 0) - (r < 0);
}

/* ------------------------------------------------------------------ */
/*  Potencias y raíces                                                 */
/* ------------------------------------------------------------------ */

/* entero ^ entero: multiplicación repetida con el desborde de 32 bits (igual que el plegado) */
int leaf_potencia_entera(int base, int exponente) {
    unsigned int resultado = 1, b = (unsigned int) base;
    if (exponente < 0) {
        if (base == 1) return 1;
        if (base == -1) return (exponente % 2 == 0) ? 1 : -1;
        if (base == 0) leaf_error_division();
        return 0;   /* 1 / base^n truncado hacia cero */
    }
    while (exponente > 0) {
        if (exponente & 1) resultado *= b;
        b *= b;
        exponente >>= 1;
    }
    return (int) resultado;
}

double leaf_potencia_decimal(double base, double exponente) {
    return pow(base, exponente);
}

double leaf_raiz_cuadrada(double x) {
    if (x < 0) error_ejecucion("raíz cuadrada de un número negativo.");
    return sqrt(x);
}

/* indice -/ radicando (como se escribe: 3 -/ 27 = 3) */
double leaf_raiz_n(double indice, double radicando) {
    if (indice == 0) error_ejecucion("raíz de índice cero.");
    if (radicando < 0) {
        /* Índice entero impar: la raíz de un negativo existe (3 -/ -27 = -3) */
        if (floor(indice) == indice && fmod(fabs(indice), 2.0) == 1.0) return -pow(-radicando, 1.0 / indice);
        error_ejecucion("raíz de índice par de un número negativo.");
    }
    return pow(radicando, 1.0 / indice);
}

/* indice -/ radicando con enteros: resultado entero (exacto si la raíz es exacta; si no, truncado) */
int leaf_raiz_n_entera(int indice, int radicando) {
    double r = leaf_raiz_n((double) indice, (double) radicando);
    double redondeado = floor(r + 0.5);
    if (fabs(r - redondeado) < 1e-9) return (int) redondeado;
    return (int) r;
}

double leaf_modulo_decimal(double a, double b) {
    if (b == 0) leaf_error_modulo();
    return fmod(a, b);
}

/* ------------------------------------------------------------------ */
/*  Arreglos                                                           */
/* ------------------------------------------------------------------ */

static void sin_memoria(void) {
    error_ejecucion("no hay memoria suficiente.");
}

LeafArreglo *leaf_arreglo_nuevo(int longitud) {
    LeafArreglo *a = (LeafArreglo *) malloc(sizeof(LeafArreglo));
    if (a == NULL) sin_memoria();
    if (longitud < 0) longitud = 0;
    a->longitud = longitud;
    a->capacidad = longitud < 4 ? 4 : longitud;
    a->datos = (unsigned char *) calloc((size_t) a->capacidad, 8);
    if (a->datos == NULL) sin_memoria();
    return a;
}

static void revisar_arreglo(LeafArreglo *a) {
    if (a == NULL) error_ejecucion("se usó un arreglo que no tiene valor.");
}

/* Dirección del elemento [indice]; revisa que el índice exista */
void *leaf_arreglo_celda(LeafArreglo *a, int indice) {
    char mensaje[128];
    revisar_arreglo(a);
    if (indice < 0 || indice >= a->longitud) {
        sprintf(mensaje, "índice %d fuera del arreglo (longitud %d).", indice, a->longitud);
        error_ejecucion(mensaje);
    }
    return a->datos + 8 * indice;
}

/* Agrega una celda vacía al final y devuelve su dirección (el código generado guarda ahí el valor) */
void *leaf_arreglo_agregar(LeafArreglo *a) {
    revisar_arreglo(a);
    if (a->longitud == a->capacidad) {
        a->capacidad *= 2;
        a->datos = (unsigned char *) realloc(a->datos, (size_t) a->capacidad * 8);
        if (a->datos == NULL) sin_memoria();
    }
    memset(a->datos + 8 * a->longitud, 0, 8);
    a->longitud++;
    return a->datos + 8 * (a->longitud - 1);
}

void leaf_arreglo_quitar(LeafArreglo *a, int indice) {
    leaf_arreglo_celda(a, indice);   /* revisa el índice */
    memmove(a->datos + 8 * indice, a->datos + 8 * (indice + 1), (size_t) (a->longitud - indice - 1) * 8);
    a->longitud--;
}

int leaf_arreglo_longitud(LeafArreglo *a) {
    revisar_arreglo(a);
    return a->longitud;
}
