package Component.Operations;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

import Component.Operations.CostoImportacion.Lote;

/**
 * Prueba del reparto del costo de importación, sin base ni servidores (no va en el jar).
 * Compilar y correr desde server/:
 *   javac --release 17 -encoding UTF-8 -cp server.jar -d /tmp/ci src/Component/Operations/RecepcionTransito.java \
 *       src/Component/Operations/CostoImportacion.java test/Component/Operations/PruebaCostoImportacion.java
 *   java -cp /tmp/ci:server.jar Component.Operations.PruebaCostoImportacion
 * Caso del encargo (developers/modulos/costo-importacion-encargo.md): 20 bolsas × R$ 300 y 2.000 frascos × R$ 1 a
 * T/C 1,30; llegan 18 (revalorizar) y 1.900 (100 a pérdida); flete R$ 500 = Bs 650 por valor → bolsa Bs 460,42 y
 * frasco Bs 1,3855.
 */
public class PruebaCostoImportacion {
    static int fallas = 0;

    public static void main(String[] args) throws Exception {
        demoRecibido();
        demoConVentaAntes();
        demoEnTransito();
        demoParcial();
        porCantidad();
        redondeo();
        sinUnidades();
        System.out.println(fallas == 0 ? "TODAS LAS PRUEBAS OK" : fallas + " FALLAS");
        System.exit(fallas == 0 ? 0 : 1);
    }

    static Lote lote(String nombre, String comprado, String precioBase, String precio, String recibido, String stock,
            String pendiente) {
        Lote l = new Lote();
        l.key_producto = nombre;
        l.modelo = nombre;
        l.comprado = new BigDecimal(comprado);
        l.precioBase = new BigDecimal(precioBase);
        l.precio = new BigDecimal(precio);
        l.recibido = new BigDecimal(recibido);
        l.stock = new BigDecimal(stock);
        l.pendiente = new BigDecimal(pendiente);
        return l;
    }

    // Bolsa: 20 × R$ 300 × 1,30 = Bs 390 c/u; llegan 18 y se revaloriza: 7.800 / 18 = 433,333333.
    static Lote bolsa(String stock) {
        return lote("Bolsa", "20", "390", "433.333333", "18", stock, "0");
    }

    // Frasco: 2.000 × R$ 1 × 1,30 = Bs 1,30; llegan 1.900 (100 a pérdida, el costo no cambia).
    static Lote frasco(String stock) {
        return lote("Frasco", "2000", "1.3", "1.3", "1900", stock, "0");
    }

    static void demoRecibido() throws Exception {
        Lote b = bolsa("18"), f = frasco("1900");
        CostoImportacion.repartir(List.of(b, f), new BigDecimal("650"), "valor");
        igual("recibido: parte bolsa", b.parte, "487.50");
        igual("recibido: parte frasco", f.parte, "162.50");
        igual("recibido: costo bolsa (2 dec)", b.precioNuevo.setScale(2, RoundingMode.HALF_UP), "460.42");
        igual("recibido: costo frasco (4 dec)", f.precioNuevo.setScale(4, RoundingMode.HALF_UP), "1.3855");
        igual("recibido: todo a inventario", b.aInventario.add(f.aInventario), "650.00");
        igual("recibido: nada a costo de venta", b.aCostoVenta.add(f.aCostoVenta), "0.00");
        igual("recibido: total", CostoImportacion.total(List.of(b, f)), "650.00");
        System.out.println("  bolsa " + b.precio + " → " + b.precioNuevo + " | frasco " + f.precio + " → " + f.precioNuevo);
    }

    /** Venta antes del cargo: 5 bolsas y 500 frascos. La parte vendida va a costo de venta. */
    static void demoConVentaAntes() throws Exception {
        Lote b = bolsa("13"), f = frasco("1400");
        CostoImportacion.repartir(List.of(b, f), new BigDecimal("650"), "valor");
        igual("venta antes: bolsa a inventario (487,5 × 13/18)", b.aInventario, "352.08");
        igual("venta antes: bolsa a costo de venta (487,5 × 5/18)", b.aCostoVenta, "135.42");
        igual("venta antes: frasco a inventario (162,5 × 1.400/1.900)", f.aInventario, "119.74");
        igual("venta antes: frasco a costo de venta (162,5 × 500/1.900)", f.aCostoVenta, "42.76");
        igual("venta antes: total", CostoImportacion.total(List.of(b, f)), "650.00");
        igual("venta antes: el costo unitario es el mismo", b.precioNuevo.setScale(2, RoundingMode.HALF_UP), "460.42");
        System.out.println("  inventario " + b.aInventario.add(f.aInventario) + ", costo de venta " + b.aCostoVenta.add(f.aCostoVenta));
    }

    /** Cargo antes de recibir: todo a Mercadería en tránsito; al recibir 18 con revalorizar, la bolsa queda igual. */
    static void demoEnTransito() throws Exception {
        Lote b = lote("Bolsa", "20", "390", "390", "0", "0", "20");
        Lote f = lote("Frasco", "2000", "1.3", "1.3", "0", "0", "2000");
        CostoImportacion.repartir(List.of(b, f), new BigDecimal("650"), "valor");
        igual("tránsito: todo a tránsito", b.aTransito.add(f.aTransito), "650.00");
        igual("tránsito: bolsa 390 + 487,5/20", b.precioNuevo, "414.375000");
        igual("tránsito: frasco 1,30 + 162,5/2.000", f.precioNuevo, "1.381250");
        // Recepción final de RecepcionTransito con revalorizar: precio × (stock + faltante) / stock.
        BigDecimal bolsaRecibida = b.precioNuevo.multiply(new BigDecimal("20")).divide(new BigDecimal("18"), 6, RoundingMode.HALF_UP);
        igual("tránsito: bolsa al recibir 18 (revalorizar)", bolsaRecibida.setScale(2, RoundingMode.HALF_UP), "460.42");
        System.out.println("  frasco: con el cargo antes de recibir, 100 × 1,38125 = 138,13 del faltante van a pérdida (no 130)");
    }

    /** Recepción parcial: 10 de 20 bolsas recibidas, 4 vendidas; el resto sigue en tránsito. */
    static void demoParcial() throws Exception {
        Lote b = lote("Bolsa", "20", "390", "390", "10", "6", "10");
        CostoImportacion.repartir(List.of(b), new BigDecimal("100"), "valor");
        igual("parcial: tránsito 100 × 10/20", b.aTransito, "50.00");
        igual("parcial: inventario 100 × 6/20", b.aInventario, "30.00");
        igual("parcial: costo de venta 100 × 4/20", b.aCostoVenta, "20.00");
        igual("parcial: costo 390 + 5", b.precioNuevo, "395.000000");
    }

    static void porCantidad() throws Exception {
        Lote b = bolsa("18"), f = frasco("1900");
        CostoImportacion.repartir(List.of(b, f), new BigDecimal("650"), "cantidad");
        igual("cantidad: bolsa", b.precioNuevo.setScale(2, RoundingMode.HALF_UP), "433.67");
        igual("cantidad: frasco", f.precioNuevo.setScale(2, RoundingMode.HALF_UP), "1.64");
        igual("cantidad: total", CostoImportacion.total(List.of(b, f)), "650.00");
    }

    /** Tres lotes iguales y 100: 33,33 + 33,33 + 33,34 (el centavo al de mayor base, el primero si empatan). */
    static void redondeo() throws Exception {
        Lote a = lote("A", "3", "10", "10", "3", "3", "0");
        Lote b = lote("B", "3", "10", "10", "3", "1", "0");
        Lote c = lote("C", "3", "10", "10", "3", "2", "0");
        CostoImportacion.repartir(List.of(a, b, c), new BigDecimal("100"), "valor");
        igual("redondeo: suma de partes", a.parte.add(b.parte).add(c.parte), "100.00");
        igual("redondeo: total del asiento", CostoImportacion.total(List.of(a, b, c)), "100.00");
        igual("redondeo: B (1 en stock, 2 vendidas) cuadra", b.aInventario.add(b.aCostoVenta), b.parte.toPlainString());
        System.out.println("  partes " + a.parte + " / " + b.parte + " / " + c.parte);
    }

    static void sinUnidades() {
        Lote a = lote("A", "10", "5", "5", "0", "0", "0");
        try {
            CostoImportacion.repartir(List.of(a), new BigDecimal("10"), "valor");
            falla("sin unidades: tenía que rechazar");
        } catch (Exception e) {
            System.out.println("ok   sin unidades: " + e.getMessage());
        }
    }

    static void igual(String que, BigDecimal valor, String esperado) {
        if (valor.compareTo(new BigDecimal(esperado)) == 0) {
            System.out.println("ok   " + que + " = " + valor.toPlainString());
        } else {
            falla(que + ": " + valor.toPlainString() + " (esperado " + esperado + ")");
        }
    }

    static void falla(String m) {
        fallas++;
        System.out.println("FALLA " + m);
    }
}
