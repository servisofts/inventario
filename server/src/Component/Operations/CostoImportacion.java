package Component.Operations;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.ArrayList;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;

import Component.Modelo;
import Component.TipoProducto;
import Servisofts.SUtil;
import Servisofts.Contabilidad.AsientoContable;
import Servisofts.Contabilidad.AsientoContableDetalle;
import Servisofts.Contabilidad.AsientoContableTipo;
import Servisofts.Server.SSSAbstract.SSSessionAbstract;
import Servisofts.SocketCliente.SocketCliente;
import Util.ConectInstance;

/**
 * Costo de importación: cargar un costo (flete, seguro, aranceles, despachante, transporte) a una compra y repartirlo
 * en el costo de sus lotes (developers/modulos/costo-importacion-encargo.md, opción C de costo-importacion-opciones.md).
 *
 * El costo de lo vendido es FIFO por lote con el precio_compra del lote al momento de la salida
 * (retirar_productos_por_modelo_almacen). Por eso el cargo sube el precio_compra de cada lote y reparte el monto así:
 * - la parte de las unidades todavía en tránsito → Mercadería en tránsito (ajuste mercaderia_transito);
 * - la parte de las unidades en stock → Inventario (cuenta del modelo o del tipo de producto);
 * - la parte de las unidades que ya salieron (vendidas o dadas de baja) → Costo de venta del tipo de producto.
 * Contrapartida (haber): la cuenta que se indique (key_cuenta_contable_haber): la del gasto que se reclasifica. El
 * pago al momento lo arma el MCP como un gasto de caja que se reclasifica en el mismo paso (caja solo acepta cuentas
 * de gasto).
 *
 * Reparto entre los lotes (método): "valor" (por defecto) = cantidad comprada × costo unitario original del lote
 * (precio × T/C, antes de revalorizar faltantes y de otros cargos); "cantidad" = unidades del lote (recibidas +
 * pendientes). Cada lote reparte su parte entre sus unidades (recibidas + pendientes): las que faltaron y se
 * resolvieron en la recepción ya no cuentan. Montos a 2 decimales; la diferencia de centavos va al lote de mayor base
 * (y, dentro del lote, al destino con más unidades) para que el asiento cuadre. El aumento del costo unitario es
 * parte / unidades con 6 decimales.
 *
 * Cada cargo deja, por lote, un cardex tipo "costo_adicional" con cantidad 0 (no mueve stock) y en data el precio
 * anterior y el nuevo, el reparto y data.key_compra_venta_costo (no key_compra_venta: Modelo.anular invierte los
 * cardex con data.key_compra_venta). El asiento lleva tags key_compra_venta, key_producto, key_costo_adicional, el
 * centro de costo del tipo de producto y linea = costo_imp_* (no está en las líneas que invierte contabilidad al
 * anular la compra).
 */
public class CostoImportacion {

    public static final String TIPO_CARDEX = "costo_adicional";
    static final String[] METODOS = { "valor", "cantidad" };

    // ---------- reparto (sin base de datos, se prueba con PruebaCostoImportacion) ----------

    /** Un lote (producto) de la compra con lo necesario para repartir, y el resultado del reparto. */
    public static class Lote {
        public String key_producto, key_modelo, modelo, key_almacen, estado_transito, decision;
        public JSONObject modeloObj, tipoProducto;
        public BigDecimal comprado = BigDecimal.ZERO, recibido = BigDecimal.ZERO, pendiente = BigDecimal.ZERO,
                faltante = BigDecimal.ZERO, stock = BigDecimal.ZERO, precio = BigDecimal.ZERO,
                precioBase = BigDecimal.ZERO;
        // resultado
        public BigDecimal base = BigDecimal.ZERO, parte = BigDecimal.ZERO, aTransito = BigDecimal.ZERO,
                aInventario = BigDecimal.ZERO, aCostoVenta = BigDecimal.ZERO, aumento = BigDecimal.ZERO,
                precioNuevo = BigDecimal.ZERO;

        public BigDecimal unidades() {
            return recibido.add(pendiente);
        }

        /** Stock del lote acotado a lo recibido (un traspaso o un conteo no lo pueden dejar fuera de rango). */
        public BigDecimal enStock() {
            return stock.max(BigDecimal.ZERO).min(recibido.max(BigDecimal.ZERO));
        }

        public BigDecimal salido() {
            return recibido.subtract(enStock()).max(BigDecimal.ZERO);
        }
    }

    /** Reparte monto (Bs, 2 decimales) entre los lotes según el método. Modifica los lotes. */
    public static void repartir(List<Lote> lotes, BigDecimal monto, String metodo) throws Exception {
        monto = monto.setScale(2, RoundingMode.HALF_UP);
        if (monto.signum() <= 0) {
            throw new Exception("El monto del costo tiene que ser mayor a 0.");
        }
        List<Lote> con = new ArrayList<>();
        BigDecimal suma = BigDecimal.ZERO;
        for (Lote l : lotes) {
            l.parte = l.aTransito = l.aInventario = l.aCostoVenta = l.aumento = BigDecimal.ZERO;
            l.precioNuevo = l.precio;
            if (l.unidades().signum() <= 0) {
                l.base = BigDecimal.ZERO;
                continue;
            }
            l.base = "cantidad".equals(metodo) ? l.unidades()
                    : (l.comprado.signum() > 0 ? l.comprado : l.unidades()).multiply(l.precioBase);
            if (l.base.signum() <= 0) {
                continue;
            }
            con.add(l);
            suma = suma.add(l.base);
        }
        if (con.isEmpty() || suma.signum() <= 0) {
            throw new Exception("La compra no tiene unidades (en tránsito, en stock o vendidas) a las que cargar el costo"
                    + ("valor".equals(metodo) ? " o sus lotes no tienen costo: pruebe el reparto por cantidad." : "."));
        }
        Lote mayor = con.get(0);
        BigDecimal asignado = BigDecimal.ZERO;
        for (Lote l : con) {
            l.parte = monto.multiply(l.base).divide(suma, 2, RoundingMode.HALF_UP);
            asignado = asignado.add(l.parte);
            if (l.base.compareTo(mayor.base) > 0) {
                mayor = l;
            }
        }
        mayor.parte = mayor.parte.add(monto.subtract(asignado));

        for (Lote l : con) {
            BigDecimal u = l.unidades();
            BigDecimal[] unidades = { l.pendiente.max(BigDecimal.ZERO), l.enStock(), l.salido() };
            BigDecimal[] montos = new BigDecimal[3];
            BigDecimal suma3 = BigDecimal.ZERO;
            int masUnidades = 0;
            for (int i = 0; i < 3; i++) {
                montos[i] = l.parte.multiply(unidades[i]).divide(u, 2, RoundingMode.HALF_UP);
                suma3 = suma3.add(montos[i]);
                if (unidades[i].compareTo(unidades[masUnidades]) > 0) {
                    masUnidades = i;
                }
            }
            montos[masUnidades] = montos[masUnidades].add(l.parte.subtract(suma3));
            l.aTransito = montos[0];
            l.aInventario = montos[1];
            l.aCostoVenta = montos[2];
            l.aumento = l.parte.divide(u, 6, RoundingMode.HALF_UP);
            l.precioNuevo = l.precio.add(l.aumento).setScale(6, RoundingMode.HALF_UP);
        }
    }

    // ---------- lecturas ----------

    /**
     * producto/getCosteoCompra { key_empresa, key_compra_venta } → data: { key_compra_venta, lotes: [...], cargos: [...] }.
     * Por lote: comprado, recibido, pendiente, faltante y decisión, stock, salido, costo unitario original (costo_base),
     * cargos por unidad (cargos_unitario), revalorización por faltante por unidad (el resto), costo unitario actual
     * (costo_final) y precio de venta del modelo.
     */
    public static void getCosteoCompra(JSONObject obj, SSSessionAbstract session) {
        ConectInstance conectInstance = null;
        try {
            conectInstance = new ConectInstance();
            String key_empresa = RecepcionTransito.key(obj.optString("key_empresa"), "key_empresa");
            String key_compra_venta = RecepcionTransito.key(obj.optString("key_compra_venta"), "key_compra_venta");
            JSONArray filas = filasLotes(conectInstance, key_empresa, key_compra_venta, false);
            JSONArray lotes = new JSONArray();
            for (int i = 0; i < filas.length(); i++) {
                JSONObject f = filas.getJSONObject(i);
                Lote l = lote(f);
                BigDecimal cargos = RecepcionTransito.dec(f, "cargos_unitario");
                BigDecimal reval = l.precio.subtract(l.precioBase).subtract(cargos);
                lotes.put(new JSONObject()
                        .put("key_producto", l.key_producto)
                        .put("key_modelo", l.key_modelo)
                        .put("key_compra_venta_detalle", f.opt("key_compra_venta_detalle"))
                        .put("modelo", f.optString("modelo"))
                        .put("unidad_medida", f.opt("unidad_medida"))
                        .put("tipo_producto", f.optString("tipo_producto"))
                        .put("fecha_on", f.opt("fecha_on"))
                        .put("estado_transito", l.estado_transito == null ? JSONObject.NULL : l.estado_transito)
                        .put("comprado", l.comprado)
                        .put("recibido", l.recibido)
                        .put("pendiente", l.pendiente)
                        .put("faltante", l.faltante)
                        .put("decision_faltante", l.decision == null ? JSONObject.NULL : l.decision)
                        .put("stock", l.stock)
                        .put("salido", l.salido())
                        .put("costo_base", l.precioBase)
                        .put("revalorizacion_unitaria", reval.abs().compareTo(new BigDecimal("0.000001")) < 0
                                ? BigDecimal.ZERO : reval.setScale(6, RoundingMode.HALF_UP))
                        .put("cargos_unitario", cargos)
                        .put("cargos_monto", RecepcionTransito.dec(f, "cargos_monto"))
                        .put("costo_final", l.precio)
                        .put("valor_en_stock", l.enStock().multiply(l.precio).setScale(2, RoundingMode.HALF_UP))
                        .put("precio_venta", f.opt("precio_venta")));
            }
            obj.put("data", new JSONObject()
                    .put("key_compra_venta", key_compra_venta)
                    .put("lotes", lotes)
                    .put("cargos", cargos(conectInstance, key_empresa, key_compra_venta, null)));
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        } finally {
            if (conectInstance != null) {
                conectInstance.close();
            }
        }
    }

    /**
     * producto/getCostosImportacion { key_empresa, key_compra_venta?, comprobante_origen? } → data: cargos vigentes
     * [{ key_costo_adicional, fecha_on, key_compra_venta, concepto, descripcion, monto, metodo, comprobante,
     *    comprobante_origen, key_asiento_contable, lotes: [{ key_producto, monto, aumento_unitario }] }].
     */
    public static void getCostosImportacion(JSONObject obj, SSSessionAbstract session) {
        ConectInstance conectInstance = null;
        try {
            conectInstance = new ConectInstance();
            String key_empresa = RecepcionTransito.key(obj.optString("key_empresa"), "key_empresa");
            String kcv = obj.optString("key_compra_venta", "");
            String origen = obj.optString("comprobante_origen", "");
            if (!origen.isEmpty() && !origen.matches("[A-Za-z0-9-]{1,40}")) {
                throw new Exception("comprobante_origen no es válido.");
            }
            obj.put("data", cargos(conectInstance, key_empresa,
                    kcv.isEmpty() ? null : RecepcionTransito.key(kcv, "key_compra_venta"),
                    origen.isEmpty() ? null : origen));
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        } finally {
            if (conectInstance != null) {
                conectInstance.close();
            }
        }
    }

    // ---------- escritura ----------

    /**
     * producto/costoAdicional {
     *   key_empresa, key_usuario, key_compra_venta, monto (Bs, moneda base), key_cuenta_contable_haber,
     *   concepto (flete, seguro, aranceles, despachante, transporte, almacenaje, otro), metodo? (valor | cantidad),
     *   descripcion?, proveedor? y detalle_monto? (para la glosa, p. ej. "R$ 500 = Bs 650"), comprobante_origen?
     *   (el gasto que se reclasifica), key_centro_costo_haber? (el centro de la línea del gasto que se reclasifica),
     *   confirmar (sin true: vista previa, no escribe nada)
     * }
     * → data: { key_costo_adicional, confirmado, glosa, monto, metodo, lotes: [...], lineas: [...], asiento_contable? }
     */
    public static void costoAdicional(JSONObject obj, SSSessionAbstract session) {
        ConectInstance conectInstance = null;
        try {
            boolean confirmar = obj.optBoolean("confirmar", false);
            conectInstance = new ConectInstance();
            if (confirmar) {
                conectInstance.Transacction();
            }
            String key_empresa = RecepcionTransito.key(obj.optString("key_empresa"), "key_empresa");
            String key_usuario = RecepcionTransito.key(obj.optString("key_usuario"), "key_usuario");
            String key_compra_venta = RecepcionTransito.key(obj.optString("key_compra_venta"), "key_compra_venta");
            String key_cuenta_haber = RecepcionTransito.key(obj.optString("key_cuenta_contable_haber"),
                    "key_cuenta_contable_haber");
            String concepto = obj.optString("concepto", "").trim().toLowerCase();
            if (!concepto.matches("[a-záéíóúñ_ ]{3,40}")) {
                throw new Exception("Indique el concepto del costo (flete, seguro, aranceles, despachante, transporte...).");
            }
            String metodo = obj.optString("metodo", "valor");
            if (!java.util.Arrays.asList(METODOS).contains(metodo)) {
                throw new Exception("Método de reparto no válido: valor o cantidad.");
            }
            BigDecimal monto = new BigDecimal(String.valueOf(obj.optDouble("monto", 0))).setScale(2, RoundingMode.HALF_UP);
            if (monto.signum() <= 0) {
                throw new Exception("El monto del costo tiene que ser mayor a 0.");
            }
            String comprobanteOrigen = obj.optString("comprobante_origen", "").trim();
            String centroHaber = obj.optString("key_centro_costo_haber", "");
            if (!centroHaber.isEmpty()) {
                RecepcionTransito.key(centroHaber, "key_centro_costo_haber");
            }

            JSONObject cuentaHaber = cuentaContable(key_cuenta_haber);
            if (cuentaHaber == null || !key_empresa.equals(cuentaHaber.optString("key_empresa"))
                    || cuentaHaber.optInt("estado", 0) <= 0) {
                throw new Exception("La cuenta de la contrapartida no es de la empresa.");
            }

            JSONArray filas = filasLotes(conectInstance, key_empresa, key_compra_venta, confirmar);
            if (filas.length() == 0) {
                throw new Exception("La compra no tiene productos de inventario en esta empresa.");
            }
            List<Lote> lotes = new ArrayList<>();
            for (int i = 0; i < filas.length(); i++) {
                lotes.add(lote(filas.getJSONObject(i)));
            }
            repartir(lotes, monto, metodo);

            String cuentaTransito = null;
            for (Lote l : lotes) {
                if (l.aTransito.signum() > 0 && cuentaTransito == null) {
                    cuentaTransito = RecepcionTransito.cuentaAjuste(key_empresa, "mercaderia_transito");
                    if (cuentaTransito == null) {
                        throw new Exception("Configure la cuenta de Mercadería en tránsito en Contabilidad → Ajustes.");
                    }
                }
            }

            String key_costo = SUtil.uuid();
            String glosa = glosa(obj, concepto, monto, lotes);
            AsientoContable asiento = new AsientoContable(AsientoContableTipo.traspaso);
            asiento.descripcion = glosa;
            asiento.observacion = glosa;
            asiento.key_empresa = key_empresa;
            asiento.key_usuario = key_usuario;
            JSONArray lineas = new JSONArray();
            BigDecimal haber = BigDecimal.ZERO;
            JSONArray resultado = new JSONArray();
            for (Lote l : lotes) {
                if (l.parte.signum() <= 0) {
                    continue;
                }
                JSONObject tags = TipoProducto.conCentro(new JSONObject()
                        .put("key_usuario", key_usuario)
                        .put("key_compra_venta", key_compra_venta)
                        .put("key_producto", l.key_producto)
                        .put("key_modelo", l.key_modelo)
                        .put("key_costo_adicional", key_costo), l.tipoProducto);
                String tp = l.tipoProducto == null ? "" : l.tipoProducto.optString("descripcion");
                if (l.aTransito.signum() > 0 && !cuentaTransito.equals(key_cuenta_haber)) {
                    linea(asiento, lineas, cuentaTransito, "Costo de importación (" + concepto + "): " + l.modelo
                            + ", " + fmt(l.pendiente) + " en tránsito", "debe", l.aTransito, tags, "costo_imp_transito");
                    haber = haber.add(l.aTransito);
                }
                if (l.aInventario.signum() > 0) {
                    String cuentaInventario = cuentaInventario(l);
                    if (cuentaInventario.isEmpty()) {
                        throw new Exception("El tipo de producto " + tp + " no tiene cuenta contable de inventario.");
                    }
                    linea(asiento, lineas, cuentaInventario, "Costo de importación (" + concepto + "): " + l.modelo
                            + ", " + fmt(l.enStock()) + " en stock", "debe", l.aInventario, tags, "costo_imp_inventario");
                    haber = haber.add(l.aInventario);
                }
                if (l.aCostoVenta.signum() > 0) {
                    String cuentaCosto = l.tipoProducto == null ? "" : l.tipoProducto.optString("key_cuenta_contable_costo", "");
                    if (cuentaCosto.isEmpty()) {
                        throw new Exception("El tipo de producto " + tp + " no tiene cuenta de costo (para la parte ya vendida).");
                    }
                    linea(asiento, lineas, cuentaCosto, "Costo de importación (" + concepto + "): " + l.modelo
                            + ", " + fmt(l.salido()) + " ya vendidos", "debe", l.aCostoVenta, tags, "costo_imp_costo_venta");
                    haber = haber.add(l.aCostoVenta);
                }
                resultado.put(new JSONObject()
                        .put("key_producto", l.key_producto)
                        .put("modelo", l.modelo)
                        .put("base", l.base.setScale(2, RoundingMode.HALF_UP))
                        .put("monto", l.parte)
                        .put("unidades", l.unidades())
                        .put("pendiente", l.pendiente)
                        .put("stock", l.enStock())
                        .put("salido", l.salido())
                        .put("a_transito", l.aTransito)
                        .put("a_inventario", l.aInventario)
                        .put("a_costo_venta", l.aCostoVenta)
                        .put("precio_compra_anterior", l.precio)
                        .put("aumento_unitario", l.aumento)
                        .put("precio_compra", l.precioNuevo));
            }
            if (haber.signum() > 0) {
                JSONObject tagsHaber = new JSONObject()
                        .put("key_usuario", key_usuario)
                        .put("key_compra_venta", key_compra_venta)
                        .put("key_costo_adicional", key_costo);
                if (!centroHaber.isEmpty()) {
                    tagsHaber.put("key_centro_costo", centroHaber);
                }
                if (!comprobanteOrigen.isEmpty()) {
                    tagsHaber.put("comprobante_origen", comprobanteOrigen);
                }
                linea(asiento, lineas, key_cuenta_haber, glosa, "haber", haber, tagsHaber, "costo_imp_contrapartida");
            }

            JSONObject data = new JSONObject()
                    .put("key_costo_adicional", key_costo)
                    .put("confirmado", confirmar)
                    .put("glosa", glosa)
                    .put("monto", monto)
                    .put("metodo", metodo)
                    .put("concepto", concepto)
                    .put("cuenta_contrapartida", cuentaHaber.optString("codigo") + " " + cuentaHaber.optString("descripcion"))
                    .put("queda_en_transito", key_cuenta_haber.equals(cuentaTransito) ? monto.subtract(haber) : BigDecimal.ZERO)
                    .put("lotes", resultado)
                    .put("lineas", lineas);

            if (!confirmar) {
                obj.put("data", data);
                obj.put("estado", "exito");
                return;
            }

            for (Lote l : lotes) {
                if (l.parte.signum() <= 0) {
                    continue;
                }
                JSONObject dataCardex = new JSONObject()
                        .put("key_costo_adicional", key_costo)
                        .put("key_compra_venta_costo", key_compra_venta)
                        .put("concepto", concepto)
                        .put("descripcion", obj.optString("descripcion", ""))
                        .put("metodo", metodo)
                        .put("monto_total", monto.toPlainString())
                        .put("monto_lote", l.parte.toPlainString())
                        .put("base", l.base.toPlainString())
                        .put("unidades", l.unidades().toPlainString())
                        .put("pendiente", l.pendiente.toPlainString())
                        .put("stock", l.enStock().toPlainString())
                        .put("salido", l.salido().toPlainString())
                        .put("a_transito", l.aTransito.toPlainString())
                        .put("a_inventario", l.aInventario.toPlainString())
                        .put("a_costo_venta", l.aCostoVenta.toPlainString())
                        .put("delta", l.aumento.toPlainString())
                        .put("precio_compra_anterior", l.precio.toPlainString())
                        .put("precio_compra", l.precioNuevo.toPlainString())
                        .put("key_cuenta_contable_haber", key_cuenta_haber)
                        .put("comprobante_origen", comprobanteOrigen)
                        .put("glosa", glosa);
                JSONObject cardex = new JSONObject()
                        .put("key", SUtil.uuid())
                        .put("key_usuario", key_usuario)
                        .put("fecha_on", SUtil.now())
                        .put("estado", 1)
                        .put("key_producto", l.key_producto)
                        .put("key_almacen", l.key_almacen)
                        .put("cantidad", 0)
                        .put("tipo", TIPO_CARDEX)
                        .put("data", dataCardex);
                conectInstance.insertObject("inventario_cardex", cardex);
                conectInstance.executeUpdate("update producto set precio_compra = " + l.precioNuevo.toPlainString()
                        + " where key = '" + RecepcionTransito.key(l.key_producto, "key_producto") + "'");
            }
            if (haber.signum() > 0) {
                JSONObject asientoData = asiento.enviar().getJSONObject("data");
                String codigo = asientoData.optString("codigo", "").replace("'", "");
                conectInstance.executeUpdate("""
                            update inventario_cardex set key_asiento_contable = '%s',
                                data = (data::jsonb || jsonb_build_object('codigo_comprobante', '%s'))::json
                            where tipo = '%s' and data->>'key_costo_adicional' = '%s'
                        """.formatted(RecepcionTransito.key(asientoData.getString("key"), "key_asiento"), codigo,
                        TIPO_CARDEX, key_costo));
                data.put("asiento_contable", asientoData);
            }
            obj.put("data", data);
            obj.put("estado", "exito");
            conectInstance.commit();
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
            if (conectInstance != null && obj.optBoolean("confirmar", false)) {
                conectInstance.rollback();
            }
        } finally {
            if (conectInstance != null) {
                conectInstance.close();
            }
        }
    }

    /**
     * producto/anularCostoAdicional { key_empresa, key_usuario, key_costo_adicional, confirmar }
     *
     * Devuelve a cada lote el costo anterior y registra el asiento inverso. Solo si después del cargo los movimientos
     * del lote se compensan en cada almacén (ninguno, o una venta y su anulación), no hubo otra recepción ni otro cargo,
     * y el costo del lote sigue siendo el que dejó el cargo. Si no, avisa qué lo impide. El gasto de caja que lo pagó
     * (si lo hubo) no se toca: se anula aparte.
     */
    public static void anularCostoAdicional(JSONObject obj, SSSessionAbstract session) {
        ConectInstance conectInstance = null;
        try {
            boolean confirmar = obj.optBoolean("confirmar", false);
            conectInstance = new ConectInstance();
            if (confirmar) {
                conectInstance.Transacction();
            }
            String key_empresa = RecepcionTransito.key(obj.optString("key_empresa"), "key_empresa");
            String key_usuario = RecepcionTransito.key(obj.optString("key_usuario"), "key_usuario");
            String key_costo = RecepcionTransito.key(obj.optString("key_costo_adicional"), "key_costo_adicional");

            JSONArray movimientos = conectInstance.ejecutarConsultaArray("""
                        select coalesce(json_agg(to_json(ic.*) order by ic.fecha_on), '[]'::json) as json
                        from inventario_cardex ic
                        join producto p on p.key = ic.key_producto
                        where ic.estado > 0 and ic.tipo = '%s'
                          and ic.data->>'key_costo_adicional' = '%s'
                          and p.key_empresa = '%s'
                    """.formatted(TIPO_CARDEX, key_costo, key_empresa));
            if (movimientos == null || movimientos.length() == 0) {
                throw new Exception("El costo de importación no existe o ya fue anulado.");
            }
            String key_asiento = "";
            JSONArray lotes = new JSONArray();
            for (int i = 0; i < movimientos.length(); i++) {
                JSONObject mov = movimientos.getJSONObject(i);
                JSONObject movData = mov.optJSONObject("data") == null ? new JSONObject() : mov.getJSONObject("data");
                String key_producto = RecepcionTransito.key(mov.getString("key_producto"), "key_producto");
                if (key_asiento.isEmpty() && !mov.isNull("key_asiento_contable")) {
                    key_asiento = mov.optString("key_asiento_contable", "");
                }
                JSONObject lote = conectInstance.ejecutarConsultaObject("select to_json(p.*) as json from producto p where p.key = '"
                        + key_producto + "'" + (confirmar ? " for update" : ""));
                String nombre = lote.optString("nombre");
                String fecha = mov.getString("fecha_on").replace("'", "");
                String key_cardex = RecepcionTransito.key(mov.getString("key"), "key_cardex");
                BigDecimal posteriores = RecepcionTransito.consultaNumero(conectInstance, """
                            select json_build_object('n', count(*)) as json from (
                                select key_almacen from inventario_cardex
                                where key_producto = '%s' and estado > 0 and key <> '%s' and fecha_on >= '%s'
                                group by key_almacen having abs(sum(cantidad)) > 0.000001
                            ) x
                        """.formatted(key_producto, key_cardex, fecha));
                if (posteriores.signum() > 0) {
                    throw new Exception("Después de este costo hubo movimientos de " + nombre
                            + " que siguen vigentes (ventas, traspasos o bajas). Anúlelos antes o registre el ajuste con otro costo.");
                }
                BigDecimal otros = RecepcionTransito.consultaNumero(conectInstance, """
                            select json_build_object('n', count(*)) as json from inventario_cardex
                            where key_producto = '%s' and estado > 0 and key <> '%s' and fecha_on >= '%s'
                              and tipo in ('%s', 'ingreso_transito')
                        """.formatted(key_producto, key_cardex, fecha, TIPO_CARDEX));
                if (otros.signum() > 0) {
                    throw new Exception("Después de este costo " + nombre
                            + " tuvo otra recepción u otro costo de importación: anule primero esos.");
                }
                BigDecimal actual = RecepcionTransito.dec(lote, "precio_compra");
                BigDecimal dejo = new BigDecimal(movData.optString("precio_compra", "0"));
                if (actual.subtract(dejo).abs().compareTo(new BigDecimal("0.000001")) > 0) {
                    throw new Exception("El costo de " + nombre + " cambió después de este cargo (" + actual.toPlainString()
                            + " en lugar de " + dejo.toPlainString() + "): no se puede anular automáticamente.");
                }
                String anterior = movData.optString("precio_compra_anterior", "");
                if (!anterior.matches("-?[0-9]+(\\.[0-9]+)?")) {
                    throw new Exception("El cargo de " + nombre + " no guardó el costo anterior.");
                }
                if (confirmar) {
                    conectInstance.executeUpdate("update inventario_cardex set estado = 0 where key = '" + key_cardex + "'");
                    conectInstance.executeUpdate("update producto set precio_compra = " + new BigDecimal(anterior).toPlainString()
                            + " where key = '" + key_producto + "'");
                }
                lotes.put(new JSONObject()
                        .put("key_producto", key_producto)
                        .put("modelo", nombre)
                        .put("monto", movData.opt("monto_lote"))
                        .put("precio_compra_actual", actual)
                        .put("precio_compra", new BigDecimal(anterior)));
            }
            JSONObject primero = movimientos.getJSONObject(0).optJSONObject("data");
            JSONObject data = new JSONObject()
                    .put("key_costo_adicional", key_costo)
                    .put("confirmado", confirmar)
                    .put("concepto", primero == null ? "" : primero.optString("concepto"))
                    .put("monto", primero == null ? "" : primero.optString("monto_total"))
                    .put("comprobante", primero == null ? "" : primero.optString("codigo_comprobante"))
                    .put("comprobante_origen", primero == null ? "" : primero.optString("comprobante_origen"))
                    .put("lotes", lotes);
            if (confirmar && !key_asiento.isEmpty()) {
                data.put("asiento_contable", asientoInverso(key_empresa, key_usuario,
                        RecepcionTransito.key(key_asiento, "key_asiento"), key_costo));
            }
            obj.put("data", data);
            obj.put("estado", "exito");
            if (confirmar) {
                conectInstance.commit();
            }
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
            if (conectInstance != null && obj.optBoolean("confirmar", false)) {
                conectInstance.rollback();
            }
        } finally {
            if (conectInstance != null) {
                conectInstance.close();
            }
        }
    }

    /**
     * Para Modelo.anular (compra): una compra con costos de importación vigentes no se anula (su valor quedaría en el
     * inventario o en tránsito sin el lote). Hay que anular antes cada costo.
     */
    public static void exigirSinCostos(ConectInstance conectInstance, String key_compra_venta) throws Exception {
        if (key_compra_venta == null || !key_compra_venta.matches("[A-Za-z0-9-]{1,64}")) {
            return;
        }
        BigDecimal n = RecepcionTransito.consultaNumero(conectInstance, """
                    select json_build_object('n', count(distinct data->>'key_costo_adicional')) as json
                    from inventario_cardex
                    where estado > 0 and tipo = '%s' and data->>'key_compra_venta_costo' = '%s'
                """.formatted(TIPO_CARDEX, key_compra_venta));
        if (n.signum() > 0) {
            throw new Exception("La compra tiene " + n.toPlainString()
                    + " costo(s) de importación cargados. Anúlelos primero (Costo de importación).");
        }
    }

    // ---------- utilidades ----------

    /**
     * Lotes de la compra: los de tránsito (producto.key_compra_venta) y los de una compra normal (cardex
     * ingreso_compra con data.key_compra_venta). Con bloquear, los lotes quedan bloqueados (for update) en la transacción.
     */
    static JSONArray filasLotes(ConectInstance c, String key_empresa, String key_compra_venta, boolean bloquear)
            throws Exception {
        String filtro = """
                    p.key_empresa = '%s' and p.estado > 0
                    and (p.key_compra_venta = '%s'
                         or exists (select 1 from inventario_cardex ic where ic.key_producto = p.key and ic.estado > 0
                                    and ic.tipo = 'ingreso_compra' and ic.data->>'key_compra_venta' = '%s'))
                """.formatted(key_empresa, key_compra_venta, key_compra_venta);
        if (bloquear) {
            c.ejecutarConsultaObject("select json_build_object('n', count(*)) as json from (select p.key from producto p where "
                    + filtro + " for update of p) x");
        }
        JSONArray arr = c.ejecutarConsultaArray("""
                    select coalesce(json_agg(x order by x.fecha_on), '[]'::json) as json from (
                        select p.key as key_producto, p.key_modelo, p.key_compra_venta_detalle, p.fecha_on, p.precio_compra, p.cantidad_compra,
                               p.estado_transito, p.cantidad_faltante, p.decision_faltante, p.key_almacen_transito,
                               m.descripcion as modelo, m.unidad_medida, m.precio_venta, m.key_tipo_producto,
                               tp.descripcion as tipo_producto,
                               coalesce((select sum(ic.cantidad) from inventario_cardex ic
                                         where ic.key_producto = p.key and ic.estado > 0), 0) as stock,
                               coalesce((select sum(ic.cantidad) from inventario_cardex ic
                                         where ic.key_producto = p.key and ic.estado > 0
                                           and ic.tipo in ('ingreso_compra', 'ingreso_transito', 'anulacion_ingreso_transito')), 0)
                                   as recibido,
                               (select ic.data->>'precio_compra_anterior' from inventario_cardex ic
                                 where ic.key_producto = p.key and ic.estado > 0
                                   and ic.tipo in ('ingreso_transito', '%2$s')
                                   and ic.data->>'precio_compra_anterior' is not null
                                 order by ic.fecha_on asc limit 1) as precio_base,
                               (select ic.key_almacen from inventario_cardex ic
                                 where ic.key_producto = p.key and ic.estado > 0 and ic.cantidad > 0
                                 order by ic.fecha_on asc limit 1) as key_almacen_ingreso,
                               coalesce((select sum((ic.data->>'delta')::numeric) from inventario_cardex ic
                                         where ic.key_producto = p.key and ic.estado > 0 and ic.tipo = '%2$s'), 0)
                                   as cargos_unitario,
                               coalesce((select sum((ic.data->>'monto_lote')::numeric) from inventario_cardex ic
                                         where ic.key_producto = p.key and ic.estado > 0 and ic.tipo = '%2$s'), 0)
                                   as cargos_monto
                        from producto p
                        left join modelo m on m.key = p.key_modelo
                        left join tipo_producto tp on tp.key = m.key_tipo_producto
                        where %1$s
                    ) x
                """.formatted(filtro, TIPO_CARDEX));
        return arr == null ? new JSONArray() : arr;
    }

    static Lote lote(JSONObject f) {
        Lote l = new Lote();
        l.key_producto = f.getString("key_producto");
        l.key_modelo = f.optString("key_modelo");
        l.modelo = f.optString("modelo", l.key_producto);
        l.estado_transito = f.isNull("estado_transito") ? null : f.optString("estado_transito", null);
        l.decision = f.isNull("decision_faltante") ? null : f.optString("decision_faltante", null);
        l.precio = RecepcionTransito.dec(f, "precio_compra");
        l.precioBase = f.isNull("precio_base") || !f.has("precio_base") ? l.precio
                : new BigDecimal(f.get("precio_base").toString());
        l.stock = RecepcionTransito.dec(f, "stock");
        l.recibido = RecepcionTransito.dec(f, "recibido");
        l.faltante = RecepcionTransito.dec(f, "cantidad_faltante");
        l.comprado = f.isNull("cantidad_compra") || !f.has("cantidad_compra") ? l.recibido
                : RecepcionTransito.dec(f, "cantidad_compra");
        boolean enTransito = "en_transito".equals(l.estado_transito) || "recibido_parcial".equals(l.estado_transito);
        l.pendiente = enTransito ? l.comprado.subtract(l.recibido).subtract(l.faltante).max(BigDecimal.ZERO)
                : BigDecimal.ZERO;
        String almacen = f.optString("key_almacen_ingreso", "");
        if (almacen.isEmpty() || f.isNull("key_almacen_ingreso")) {
            almacen = f.isNull("key_almacen_transito") ? "" : f.optString("key_almacen_transito", "");
        }
        l.key_almacen = almacen;
        if (!f.isNull("key_tipo_producto") && f.has("key_tipo_producto")) {
            l.modeloObj = Modelo.getByKey(l.key_modelo);
            l.tipoProducto = TipoProducto.getByKey(f.getString("key_tipo_producto"));
        }
        return l;
    }

    static String cuentaInventario(Lote l) {
        String cuenta = l.tipoProducto == null ? "" : l.tipoProducto.optString("key_cuenta_contable", "");
        if (l.modeloObj != null && !l.modeloObj.isNull("key_cuenta_contable_inventario")
                && !l.modeloObj.optString("key_cuenta_contable_inventario").isEmpty()) {
            cuenta = l.modeloObj.getString("key_cuenta_contable_inventario");
        }
        return cuenta;
    }

    static void linea(AsientoContable asiento, JSONArray lineas, String cuenta, String glosa, String tipo,
            BigDecimal monto, JSONObject tags, String linea) {
        JSONObject t = new JSONObject(tags.toString()).put("linea", linea);
        asiento.setDetalle(new AsientoContableDetalle(cuenta, recortar(glosa, 250), tipo, monto.doubleValue(),
                monto.doubleValue(), t));
        lineas.put(new JSONObject().put("key_cuenta_contable", cuenta).put("glosa", recortar(glosa, 250))
                .put(tipo, monto).put("linea", linea).put("tags", t));
    }

    /** "Costo de importación: flete R$ 500 = Bs 650 a la compra a Distribuidora Paulista: 18 Cápsulas…, 1.900 Frascos…" */
    static String glosa(JSONObject obj, String concepto, BigDecimal monto, List<Lote> lotes) {
        String detalle = obj.optString("detalle_monto", "").trim();
        String proveedor = obj.optString("proveedor", "").trim();
        String descripcion = obj.optString("descripcion", "").trim();
        StringBuilder sb = new StringBuilder("Costo de importación: ").append(concepto).append(" ")
                .append(detalle.isEmpty() ? "Bs " + fmt(monto) : detalle);
        if (!descripcion.isEmpty() && !descripcion.equalsIgnoreCase(concepto)) {
            sb.append(" (").append(descripcion).append(")");
        }
        sb.append(" a la compra").append(proveedor.isEmpty() ? "" : " a " + proveedor).append(": ");
        boolean primero = true;
        for (Lote l : lotes) {
            if (l.parte.signum() <= 0) {
                continue;
            }
            sb.append(primero ? "" : ", ").append(fmt(l.unidades())).append(" ").append(l.modelo);
            primero = false;
        }
        return recortar(sb.toString(), 250);
    }

    static String recortar(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    /** Número a la boliviana: 1.900 / 460,42. */
    public static String fmt(BigDecimal n) {
        DecimalFormatSymbols s = new DecimalFormatSymbols();
        s.setGroupingSeparator('.');
        s.setDecimalSeparator(',');
        return new DecimalFormat("#,##0.##", s).format(n);
    }

    static JSONObject cuentaContable(String key) {
        JSONObject r = SocketCliente.sendSinc("contabilidad", new JSONObject()
                .put("component", "cuenta_contable").put("type", "getByKey").put("key", key));
        return r == null ? null : r.optJSONObject("data");
    }

    static JSONArray cargos(ConectInstance c, String key_empresa, String key_compra_venta, String comprobanteOrigen)
            throws Exception {
        String filtro = (key_compra_venta == null ? "" : " and ic.data->>'key_compra_venta_costo' = '" + key_compra_venta + "'")
                + (comprobanteOrigen == null ? "" : " and ic.data->>'comprobante_origen' = '" + comprobanteOrigen + "'");
        JSONArray arr = c.ejecutarConsultaArray("""
                    select coalesce(json_agg(x order by x.fecha_on), '[]'::json) as json from (
                        select ic.data->>'key_costo_adicional' as key_costo_adicional,
                               min(ic.fecha_on) as fecha_on,
                               max(ic.data->>'key_compra_venta_costo') as key_compra_venta,
                               max(ic.data->>'concepto') as concepto,
                               max(ic.data->>'descripcion') as descripcion,
                               max(ic.data->>'monto_total') as monto,
                               max(ic.data->>'metodo') as metodo,
                               max(ic.data->>'codigo_comprobante') as comprobante,
                               max(ic.data->>'comprobante_origen') as comprobante_origen,
                               max(ic.data->>'glosa') as glosa,
                               max(ic.key_asiento_contable) as key_asiento_contable,
                               json_agg(json_build_object('key_producto', ic.key_producto,
                                   'monto', ic.data->>'monto_lote', 'aumento_unitario', ic.data->>'delta',
                                   'a_transito', ic.data->>'a_transito', 'a_inventario', ic.data->>'a_inventario',
                                   'a_costo_venta', ic.data->>'a_costo_venta')) as lotes
                        from inventario_cardex ic
                        join producto p on p.key = ic.key_producto
                        where ic.estado > 0 and ic.tipo = '%s' and p.key_empresa = '%s'%s
                        group by ic.data->>'key_costo_adicional'
                    ) x
                """.formatted(TIPO_CARDEX, key_empresa, filtro));
        return arr == null ? new JSONArray() : arr;
    }

    /** Pide a contabilidad las líneas del asiento del cargo y registra el asiento con debe y haber cambiados. */
    static JSONObject asientoInverso(String key_empresa, String key_usuario, String key_asiento, String key_costo)
            throws Exception {
        JSONObject resp = SocketCliente.sendSinc("contabilidad", new JSONObject()
                .put("component", "asiento_contable_detalle")
                .put("type", "getAll")
                .put("key_asiento_contable", key_asiento));
        if (resp == null || !"exito".equals(resp.optString("estado")) || resp.optJSONObject("data") == null
                || resp.getJSONObject("data").isEmpty()) {
            throw new Exception("No se pudo leer el asiento del costo de importación en contabilidad.");
        }
        JSONObject lineas = resp.getJSONObject("data");
        AsientoContable asiento = new AsientoContable(AsientoContableTipo.traspaso);
        asiento.descripcion = "Anulación de costo de importación";
        asiento.observacion = "Anula el costo de importación " + key_costo;
        asiento.key_empresa = key_empresa;
        asiento.key_usuario = key_usuario;
        for (String k : lineas.keySet()) {
            JSONObject l = lineas.getJSONObject(k);
            if (l.optInt("estado", 1) <= 0) {
                continue;
            }
            double debe = l.isNull("debe") ? 0 : l.optDouble("debe", 0);
            double haber = l.isNull("haber") ? 0 : l.optDouble("haber", 0);
            double debeMe = l.isNull("debe_me") ? debe : l.optDouble("debe_me", debe);
            double haberMe = l.isNull("haber_me") ? haber : l.optDouble("haber_me", haber);
            boolean eraDebe = debe > 0;
            double m = eraDebe ? debe : haber;
            if (m <= 0) {
                continue;
            }
            JSONObject tags = l.optJSONObject("tags") == null ? new JSONObject()
                    : new JSONObject(l.getJSONObject("tags").toString());
            tags.put("linea", "costo_imp_anulacion").put("key_usuario", key_usuario);
            asiento.setDetalle(new AsientoContableDetalle(l.getString("key_cuenta_contable"),
                    recortar("Anulación: " + l.optString("descripcion", l.optString("glosa", "")), 250),
                    eraDebe ? "haber" : "debe", m, eraDebe ? debeMe : haberMe, tags));
        }
        return asiento.enviar().getJSONObject("data");
    }

    /** Para pruebas sin servidor: suma de los montos de los lotes. */
    static BigDecimal total(List<Lote> lotes) {
        BigDecimal t = BigDecimal.ZERO;
        for (Lote l : lotes) {
            t = t.add(l.aTransito).add(l.aInventario).add(l.aCostoVenta);
        }
        return t.setScale(2, RoundingMode.HALF_UP);
    }

}
