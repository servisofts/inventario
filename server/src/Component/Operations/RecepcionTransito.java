package Component.Operations;

import java.math.BigDecimal;
import java.math.RoundingMode;

import org.json.JSONArray;
import org.json.JSONObject;

import Component.InventarioCardex;
import Component.Modelo;
import Component.TipoProducto;
import Contabilidad.ContaHook;
import Models.TipoMovimientoCardex;
import Servisofts.SPGConect;
import Servisofts.SUtil;
import Servisofts.Contabilidad.AsientoContable;
import Servisofts.Contabilidad.AsientoContableDetalle;
import Servisofts.Contabilidad.AsientoContableTipo;
import Servisofts.Server.SSSAbstract.SSSessionAbstract;
import Util.ConectInstance;

/**
 * Mercadería en tránsito (plan developers/modulos/inventario-transito-plan.md §10.1).
 *
 * La compra en tránsito (Modelo.compraCaja con data.en_transito) deja el lote (producto) con su costo, sin cardex y
 * con estado_transito = 'en_transito'. La recepción le da el stock con cardex ingreso_transito y pasa el valor de
 * Mercadería en tránsito (ajuste mercaderia_transito) a la cuenta de inventario del producto.
 *
 * En la recepción final, lo que no llegó se decide por lote:
 * - revalorizar: el valor del faltante queda en el inventario y sube el costo del lote (si ya no queda stock del
 *   lote, va al costo de venta del tipo de producto);
 * - perdida: el valor del faltante va a la cuenta elegida o al ajuste inventario_perdida_por_merma;
 * - no_comprado: el valor del faltante va a la cuenta elegida (cuenta por cobrar de la compradora o del proveedor).
 *
 * Montos: cada recepción acredita round(acumulado_después × precio) − round(acumulado_antes × precio), así la suma de
 * todas las recepciones de un lote es exactamente round(cantidad_compra × precio), lo que cargó la compra.
 */
public class RecepcionTransito {

    static final String[] DECISIONES = { "revalorizar", "perdida", "no_comprado" };

    /** producto/getTransito { key_empresa, key_sucursal? } → data: lotes pendientes (get_stock_transito). */
    public static void getTransito(JSONObject obj, SSSessionAbstract session) {
        try {
            String key_empresa = key(obj.optString("key_empresa"), "key_empresa");
            String key_sucursal = obj.optString("key_sucursal", "");
            String sucursal = key_sucursal.isEmpty() ? "null" : "'" + key(key_sucursal, "key_sucursal") + "'";
            JSONArray data = SPGConect.ejecutarConsultaArray(
                    "select get_stock_transito('" + key_empresa + "', " + sucursal + ") as json");
            obj.put("data", data == null ? new JSONArray() : data);
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        }
    }

    /**
     * producto/getRecepcionesTransito { key_empresa, key_almacen?, limite? (20 por defecto, máx. 100) }
     * → data: recepciones vigentes (con algún ingreso_transito activo), la más nueva primero:
     * [{ key_recepcion_transito, fecha_on, key_almacen, key_usuario, key_asiento_contable, cantidad, faltante,
     *    productos: [{ key_producto, modelo, cantidad, faltante, decision }] }]
     * Sirve para anular una recepción después (anularRecepcionTransito).
     */
    public static void getRecepcionesTransito(JSONObject obj, SSSessionAbstract session) {
        try {
            String key_empresa = key(obj.optString("key_empresa"), "key_empresa");
            String key_almacen = obj.optString("key_almacen", "");
            String filtroAlmacen = key_almacen.isEmpty() ? ""
                    : " and ic.key_almacen = '" + key(key_almacen, "key_almacen") + "'";
            int limite = Math.max(1, Math.min(100, obj.optInt("limite", 20)));
            JSONArray data = SPGConect.ejecutarConsultaArray("""
                        select coalesce(json_agg(r order by r.fecha_on desc), '[]'::json) as json from (
                            select ic.data->>'key_recepcion_transito' as key_recepcion_transito,
                                   min(ic.fecha_on) as fecha_on,
                                   (array_agg(ic.key_almacen))[1] as key_almacen,
                                   (array_agg(ic.key_usuario))[1] as key_usuario,
                                   (array_agg(ic.key_asiento_contable) filter (where ic.key_asiento_contable is not null))[1]
                                       as key_asiento_contable,
                                   sum(ic.cantidad) as cantidad,
                                   sum(coalesce(nullif(ic.data->>'faltante', '')::numeric, 0)) as faltante,
                                   json_agg(json_build_object(
                                       'key_producto', ic.key_producto,
                                       'modelo', coalesce(m.descripcion, p.nombre),
                                       'cantidad', ic.cantidad,
                                       'faltante', ic.data->>'faltante',
                                       'decision', ic.data->>'decision') order by ic.fecha_on) as productos
                            from inventario_cardex ic
                            join producto p on p.key = ic.key_producto
                            left join modelo m on m.key = p.key_modelo
                            where ic.estado > 0
                              and ic.tipo = 'ingreso_transito'
                              and ic.data->>'key_recepcion_transito' is not null
                              and p.key_empresa = '%s'%s
                            group by ic.data->>'key_recepcion_transito'
                            order by min(ic.fecha_on) desc
                            limit %d
                        ) r
                    """.formatted(key_empresa, filtroAlmacen, limite));
            obj.put("data", data == null ? new JSONArray() : data);
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        }
    }

    /**
     * producto/recepcionTransito {
     *   key_empresa, key_usuario, key_almacen? (si no, el almacén destino de la compra), final (bool), observacion?,
     *   detalle: [{ key_producto, cantidad, decision? (con final y faltante), key_cuenta_contable? }]
     * }
     */
    public static void recepcionTransito(JSONObject obj, SSSessionAbstract session) {
        ConectInstance conectInstance = null;
        try {
            conectInstance = new ConectInstance();
            conectInstance.Transacction();

            String key_empresa = key(obj.optString("key_empresa"), "key_empresa");
            String key_usuario = key(obj.optString("key_usuario"), "key_usuario");
            boolean esFinal = obj.optBoolean("final", false);
            JSONArray detalle = obj.optJSONArray("detalle");
            if (detalle == null || detalle.length() == 0) {
                throw new Exception("La recepción no tiene productos.");
            }

            String cuentaTransito = cuentaAjuste(key_empresa, "mercaderia_transito");
            if (cuentaTransito == null) {
                throw new Exception("Configure la cuenta de Mercadería en tránsito en Contabilidad → Ajustes.");
            }

            String key_recepcion = SUtil.uuid();
            AsientoContable asiento = new AsientoContable(AsientoContableTipo.traspaso);
            asiento.descripcion = "Recepción de mercadería en tránsito";
            String observacion = obj.optString("observacion", "").trim();
            // contabilidad rechaza el asiento sin observación (la app no la envía)
            asiento.observacion = observacion.isEmpty() ? "Recepción de mercadería en tránsito" : observacion;
            asiento.key_empresa = key_empresa;
            asiento.key_usuario = key_usuario;
            BigDecimal totalAsiento = BigDecimal.ZERO;

            JSONArray lotes = new JSONArray();
            for (int i = 0; i < detalle.length(); i++) {
                JSONObject item = detalle.getJSONObject(i);
                String key_producto = key(item.optString("key_producto"), "key_producto");

                JSONObject lote = conectInstance.ejecutarConsultaObject("""
                            select to_json(p.*) as json from producto p
                            where p.key = '%s' and p.key_empresa = '%s' and p.estado > 0
                            for update
                        """.formatted(key_producto, key_empresa));
                if (lote == null || lote.isEmpty()) {
                    throw new Exception("El producto en tránsito " + key_producto + " no existe.");
                }
                String estadoTransito = lote.optString("estado_transito", "");
                if (!estadoTransito.equals("en_transito") && !estadoTransito.equals("recibido_parcial")) {
                    throw new Exception("El producto " + lote.optString("nombre") + " no tiene mercadería en tránsito pendiente.");
                }

                JSONObject modelo = Modelo.getByKey(lote.getString("key_modelo"));
                JSONObject tipoProducto = TipoProducto.getByKey(modelo.getString("key_tipo_producto"));
                String cuentaInventario = tipoProducto.optString("key_cuenta_contable", "");
                if (!modelo.isNull("key_cuenta_contable_inventario")
                        && !modelo.optString("key_cuenta_contable_inventario").isEmpty()) {
                    cuentaInventario = modelo.getString("key_cuenta_contable_inventario");
                }
                if (cuentaInventario.isEmpty()) {
                    throw new Exception("El tipo de producto " + tipoProducto.optString("descripcion")
                            + " no tiene cuenta contable de inventario.");
                }

                String key_almacen = item.optString("key_almacen",
                        obj.optString("key_almacen", lote.optString("key_almacen_transito", "")));
                JSONObject almacen = conectInstance.ejecutarConsultaObject("""
                            select to_json(a.*) as json from almacen a where a.key = '%s' and a.estado > 0
                        """.formatted(key(key_almacen, "key_almacen")));
                if (almacen == null || almacen.isEmpty()) {
                    throw new Exception("No se encontró el almacén de destino.");
                }

                BigDecimal comprado = dec(lote, "cantidad_compra");
                BigDecimal faltantePrevio = dec(lote, "cantidad_faltante");
                BigDecimal recibidoPrevio = consultaNumero(conectInstance, """
                            select json_build_object('n', coalesce(sum(cantidad), 0)) as json from inventario_cardex
                            where key_producto = '%s' and estado > 0
                              and tipo in ('ingreso_transito', 'anulacion_ingreso_transito')
                        """.formatted(key_producto));
                BigDecimal stockActual = consultaNumero(conectInstance, """
                            select json_build_object('n', coalesce(sum(cantidad), 0)) as json from inventario_cardex
                            where key_producto = '%s' and estado > 0
                        """.formatted(key_producto));
                BigDecimal pendiente = comprado.subtract(recibidoPrevio).subtract(faltantePrevio);

                BigDecimal cantidad = new BigDecimal(String.valueOf(item.optDouble("cantidad", 0)));
                if (cantidad.signum() < 0) {
                    throw new Exception("La cantidad recibida no puede ser negativa.");
                }
                if (cantidad.compareTo(pendiente) > 0) {
                    throw new Exception("De " + modelo.getString("descripcion") + " solo quedan " + pendiente.stripTrailingZeros().toPlainString()
                            + " en tránsito y se quieren recibir " + cantidad.stripTrailingZeros().toPlainString() + ".");
                }
                BigDecimal faltante = esFinal ? pendiente.subtract(cantidad) : BigDecimal.ZERO;
                if (cantidad.signum() == 0 && faltante.signum() == 0) {
                    throw new Exception("No hay nada que recibir de " + modelo.getString("descripcion") + ".");
                }

                String decision = null;
                if (faltante.signum() > 0) {
                    decision = item.optString("decision", "");
                    if (!java.util.Arrays.asList(DECISIONES).contains(decision)) {
                        throw new Exception("Faltan " + faltante.stripTrailingZeros().toPlainString() + " de " + modelo.getString("descripcion")
                                + ": elija revalorizar, perdida o no_comprado.");
                    }
                }

                // Montos (ver javadoc): precio del lote antes de revalorizar.
                BigDecimal precio = dec(lote, "precio_compra");
                BigDecimal antes = recibidoPrevio.add(faltantePrevio);
                BigDecimal despuesRecibido = antes.add(cantidad);
                BigDecimal despues = despuesRecibido.add(faltante);
                BigDecimal montoRecibido = monto(despuesRecibido, precio).subtract(monto(antes, precio));
                BigDecimal montoFaltante = monto(despues, precio).subtract(monto(despuesRecibido, precio));
                BigDecimal montoTransito = montoRecibido.add(montoFaltante);

                JSONObject tags = new JSONObject()
                        .put("key_usuario", key_usuario)
                        .put("key_sucursal", almacen.optString("key_sucursal"))
                        .put("key_almacen", almacen.getString("key"))
                        .put("key_producto", key_producto)
                        .put("key_modelo", modelo.getString("key"))
                        .put("key_compra_venta_transito", lote.optString("key_compra_venta"))
                        .put("key_recepcion_transito", key_recepcion);
                tags = TipoProducto.conCentro(tags, tipoProducto); // centro de costo del tipo de producto (centros-costo)
                String nombre = modelo.getString("descripcion");

                // Faltante: a dónde va su valor y si cambia el costo del lote.
                BigDecimal precioNuevo = precio;
                String cuentaFaltante = null;
                if (decision != null) {
                    switch (decision) {
                        case "revalorizar" -> {
                            BigDecimal stockQueda = stockActual.add(cantidad);
                            if (stockQueda.signum() > 0) {
                                cuentaFaltante = cuentaInventario;
                                precioNuevo = precio.multiply(stockQueda.add(faltante))
                                        .divide(stockQueda, 6, RoundingMode.HALF_UP);
                            } else {
                                // Ya no queda nada del lote: lo que se pagó por el faltante es costo de lo vendido.
                                cuentaFaltante = tipoProducto.optString("key_cuenta_contable_costo", "");
                                if (cuentaFaltante.isEmpty()) {
                                    throw new Exception("El tipo de producto " + tipoProducto.optString("descripcion")
                                            + " no tiene cuenta de costo para revalorizar un lote ya vendido.");
                                }
                            }
                        }
                        case "perdida" -> {
                            cuentaFaltante = item.optString("key_cuenta_contable", "");
                            if (cuentaFaltante.isEmpty()) {
                                cuentaFaltante = cuentaAjuste(key_empresa, "inventario_perdida_por_merma");
                            }
                            if (cuentaFaltante == null || cuentaFaltante.isEmpty()) {
                                throw new Exception("Elija la cuenta de pérdida o configure el ajuste de pérdida por merma.");
                            }
                        }
                        case "no_comprado" -> {
                            cuentaFaltante = item.optString("key_cuenta_contable", "");
                            if (cuentaFaltante.isEmpty()) {
                                throw new Exception("Elija la cuenta donde queda lo no comprado de " + nombre
                                        + " (por ejemplo, la cuenta por cobrar de la compradora).");
                            }
                        }
                    }
                }

                if (montoRecibido.signum() > 0) {
                    asiento.setDetalle(new AsientoContableDetalle(cuentaInventario,
                            "Recepción en tránsito: " + nombre + " (" + cantidad.stripTrailingZeros().toPlainString() + ")",
                            "debe", montoRecibido.doubleValue(), montoRecibido.doubleValue(),
                            new JSONObject(tags.toString()).put("linea", "recepcion")));
                }
                if (montoFaltante.signum() > 0) {
                    asiento.setDetalle(new AsientoContableDetalle(cuentaFaltante,
                            "Faltante en tránsito (" + decision + "): " + nombre + " ("
                                    + faltante.stripTrailingZeros().toPlainString() + ")",
                            "debe", montoFaltante.doubleValue(), montoFaltante.doubleValue(),
                            new JSONObject(tags.toString()).put("linea", "faltante").put("decision", decision)));
                }
                if (montoTransito.signum() > 0) {
                    asiento.setDetalle(new AsientoContableDetalle(cuentaTransito,
                            "Sale de tránsito: " + nombre,
                            "haber", montoTransito.doubleValue(), montoTransito.doubleValue(),
                            new JSONObject(tags.toString()).put("linea", "transito")));
                    totalAsiento = totalAsiento.add(montoTransito);
                }

                // Un cardex por lote y recepción, también con cantidad 0 cuando solo se decide el faltante: guarda el
                // precio anterior y el faltante para poder anular la recepción.
                if (cantidad.signum() > 0 || faltante.signum() > 0) {
                    JSONObject dataExtra = new JSONObject()
                            .put("key_compra_venta", lote.optString("key_compra_venta"))
                            .put("key_compra_venta_detalle", lote.optString("key_compra_venta_detalle"))
                            .put("key_recepcion_transito", key_recepcion)
                            .put("precio_compra_anterior", precio.toPlainString())
                            .put("precio_compra", precioNuevo.toPlainString())
                            .put("faltante", faltante.toPlainString())
                            .put("decision", decision == null ? JSONObject.NULL : decision);
                    JSONObject cardex = InventarioCardex.CrearMovimiento(key_producto,
                            TipoMovimientoCardex.ingreso_transito, cantidad.doubleValue(), almacen.getString("key"),
                            key_usuario, dataExtra);
                    conectInstance.insertObject("inventario_cardex", cardex);
                }

                boolean completo = esFinal || pendiente.subtract(cantidad).signum() <= 0;
                conectInstance.ejecutarUpdate("""
                            update producto set
                                estado_transito = '%s',
                                precio_compra = %s,
                                cantidad_faltante = %s,
                                decision_faltante = %s
                            where key = '%s'
                        """.formatted(
                        completo ? "recibido" : "recibido_parcial",
                        precioNuevo.toPlainString(),
                        faltante.signum() > 0 ? faltantePrevio.add(faltante).toPlainString() : "cantidad_faltante",
                        decision != null ? "'" + decision + "'" : "decision_faltante",
                        key_producto));

                lotes.put(new JSONObject()
                        .put("key_producto", key_producto)
                        .put("modelo", nombre)
                        .put("comprado", comprado)
                        .put("recibido", recibidoPrevio.add(cantidad))
                        .put("faltante", faltantePrevio.add(faltante))
                        .put("decision", decision == null ? JSONObject.NULL : decision)
                        .put("precio_compra_anterior", precio)
                        .put("precio_compra", precioNuevo)
                        .put("estado_transito", completo ? "recibido" : "recibido_parcial")
                        .put("monto", montoTransito));
            }

            JSONObject data = new JSONObject().put("key_recepcion_transito", key_recepcion).put("lotes", lotes);
            if (totalAsiento.signum() > 0) {
                JSONObject asientoData = asiento.enviar().getJSONObject("data");
                conectInstance.ejecutarUpdate("""
                            update inventario_cardex set key_asiento_contable = '%s'
                            where data->>'key_recepcion_transito' = '%s'
                        """.formatted(key(asientoData.getString("key"), "key_asiento"), key_recepcion));
                data.put("asiento_contable", asientoData);
            }
            obj.put("data", data);
            obj.put("estado", "exito");
            conectInstance.commit();
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
            if (conectInstance != null) {
                conectInstance.rollback();
            }
        } finally {
            if (conectInstance != null) {
                conectInstance.close();
            }
        }
    }

    /**
     * producto/anularRecepcionTransito { key_empresa, key_usuario, key_recepcion_transito }
     *
     * Anula una recepción entera (todos sus lotes). Solo si después de ella los movimientos de esos lotes se compensan
     * en cada almacén (ninguno, o una venta y su anulación): así el stock recibido sigue completo y el costo anterior se puede
     * devolver sin descuadrar lo vendido. Los cardex de la recepción quedan con estado 0, el lote vuelve a su costo,
     * faltante y estado anteriores, y se registra el asiento inverso.
     */
    public static void anularRecepcionTransito(JSONObject obj, SSSessionAbstract session) {
        ConectInstance conectInstance = null;
        try {
            conectInstance = new ConectInstance();
            conectInstance.Transacction();

            String key_empresa = key(obj.optString("key_empresa"), "key_empresa");
            String key_usuario = key(obj.optString("key_usuario"), "key_usuario");
            String key_recepcion = key(obj.optString("key_recepcion_transito"), "key_recepcion_transito");

            JSONArray movimientos = conectInstance.ejecutarConsultaArray("""
                        select coalesce(json_agg(to_json(ic.*) order by ic.fecha_on), '[]'::json) as json
                        from inventario_cardex ic
                        join producto p on p.key = ic.key_producto
                        where ic.estado > 0
                          and ic.tipo = 'ingreso_transito'
                          and ic.data->>'key_recepcion_transito' = '%s'
                          and p.key_empresa = '%s'
                    """.formatted(key_recepcion, key_empresa));
            if (movimientos == null || movimientos.length() == 0) {
                throw new Exception("La recepción no existe o ya fue anulada.");
            }

            String key_asiento = "";
            JSONArray lotes = new JSONArray();
            for (int i = 0; i < movimientos.length(); i++) {
                JSONObject mov = movimientos.getJSONObject(i);
                JSONObject movData = mov.optJSONObject("data") == null ? new JSONObject() : mov.getJSONObject("data");
                String key_producto = key(mov.getString("key_producto"), "key_producto");
                if (key_asiento.isEmpty() && !mov.isNull("key_asiento_contable")) {
                    key_asiento = mov.optString("key_asiento_contable", "");
                }

                JSONObject lote = conectInstance.ejecutarConsultaObject("""
                            select to_json(p.*) as json from producto p where p.key = '%s' for update
                        """.formatted(key_producto));
                // Movimientos posteriores del lote que no se compensan, por almacén. Una venta anulada (egreso y su
                // anulación) suma 0 y no impide anular; un traspaso a otro almacén sí (el stock ya no está donde entró).
                BigDecimal posteriores = consultaNumero(conectInstance, """
                            select json_build_object('n', count(*)) as json from (
                                select key_almacen from inventario_cardex
                                where key_producto = '%s' and estado > 0 and key <> '%s' and fecha_on >= '%s'
                                group by key_almacen having abs(sum(cantidad)) > 0.000001
                            ) x
                        """.formatted(key_producto, key(mov.getString("key"), "key_cardex"),
                        mov.getString("fecha_on").replace("'", "")));
                if (posteriores.signum() > 0) {
                    throw new Exception("Después de esta recepción hubo movimientos de " + lote.optString("nombre")
                            + " que siguen vigentes (ventas, traspasos, bajas u otra recepción). Anúlelos antes o no se puede anular.");
                }
                // Un costo de importación posterior (cardex costo_adicional, cantidad 0) subió el costo del lote: volver al
                // precio anterior de la recepción lo borraría. Se anula primero el costo.
                BigDecimal costos = consultaNumero(conectInstance, """
                            select json_build_object('n', count(*)) as json from inventario_cardex
                            where key_producto = '%s' and estado > 0 and tipo = '%s' and fecha_on >= '%s'
                        """.formatted(key_producto, CostoImportacion.TIPO_CARDEX, mov.getString("fecha_on").replace("'", "")));
                if (costos.signum() > 0) {
                    throw new Exception("Después de esta recepción se cargó un costo de importación a " + lote.optString("nombre")
                            + ". Anule primero ese costo.");
                }

                conectInstance.ejecutarUpdate("update inventario_cardex set estado = 0 where key = '"
                        + key(mov.getString("key"), "key_cardex") + "'");

                BigDecimal faltanteAnulado = new BigDecimal(movData.optString("faltante", "0"));
                BigDecimal faltanteQueda = dec(lote, "cantidad_faltante").subtract(faltanteAnulado);
                BigDecimal recibidoQueda = consultaNumero(conectInstance, """
                            select json_build_object('n', coalesce(sum(cantidad), 0)) as json from inventario_cardex
                            where key_producto = '%s' and estado > 0
                              and tipo in ('ingreso_transito', 'anulacion_ingreso_transito')
                        """.formatted(key_producto));
                String precioAnterior = movData.optString("precio_compra_anterior", "");
                if (!precioAnterior.matches("-?[0-9]+(\\.[0-9]+)?")) {
                    precioAnterior = lote.get("precio_compra").toString();
                }
                boolean sinNada = recibidoQueda.signum() <= 0 && faltanteQueda.signum() <= 0;
                conectInstance.ejecutarUpdate("""
                            update producto set
                                estado_transito = '%s',
                                precio_compra = %s,
                                cantidad_faltante = %s,
                                decision_faltante = %s
                            where key = '%s'
                        """.formatted(
                        sinNada ? "en_transito" : "recibido_parcial",
                        new BigDecimal(precioAnterior).toPlainString(),
                        faltanteQueda.signum() > 0 ? faltanteQueda.toPlainString() : "null",
                        faltanteQueda.signum() > 0 ? "decision_faltante" : "null",
                        key_producto));

                lotes.put(new JSONObject()
                        .put("key_producto", key_producto)
                        .put("modelo", lote.optString("nombre"))
                        .put("cantidad_anulada", mov.get("cantidad"))
                        .put("faltante_anulado", faltanteAnulado)
                        .put("precio_compra", precioAnterior)
                        .put("estado_transito", sinNada ? "en_transito" : "recibido_parcial"));
            }

            JSONObject data = new JSONObject().put("key_recepcion_transito", key_recepcion).put("lotes", lotes);
            if (!key_asiento.isEmpty()) {
                data.put("asiento_contable", asientoInverso(key_empresa, key_usuario, key(key_asiento, "key_asiento"),
                        key_recepcion));
            }
            obj.put("data", data);
            obj.put("estado", "exito");
            conectInstance.commit();
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
            if (conectInstance != null) {
                conectInstance.rollback();
            }
        } finally {
            if (conectInstance != null) {
                conectInstance.close();
            }
        }
    }

    /** Pide a contabilidad las líneas del asiento de la recepción y registra el asiento con debe y haber cambiados. */
    static JSONObject asientoInverso(String key_empresa, String key_usuario, String key_asiento, String key_recepcion)
            throws Exception {
        JSONObject send = new JSONObject()
                .put("component", "asiento_contable_detalle")
                .put("type", "getAll")
                .put("key_asiento_contable", key_asiento);
        JSONObject resp = Servisofts.SocketCliente.SocketCliente.sendSinc("contabilidad", send);
        if (resp == null || !"exito".equals(resp.optString("estado")) || resp.optJSONObject("data") == null
                || resp.getJSONObject("data").isEmpty()) {
            throw new Exception("No se pudo leer el asiento de la recepción en contabilidad.");
        }
        JSONObject lineas = resp.getJSONObject("data");

        AsientoContable asiento = new AsientoContable(AsientoContableTipo.traspaso);
        asiento.descripcion = "Anulación de recepción de mercadería en tránsito";
        asiento.observacion = "Anula la recepción " + key_recepcion;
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
            double monto = eraDebe ? debe : haber;
            if (monto <= 0) {
                continue;
            }
            JSONObject tags = l.optJSONObject("tags") == null ? new JSONObject() : new JSONObject(l.getJSONObject("tags").toString());
            tags.put("linea", "anulacion").put("key_usuario", key_usuario);
            asiento.setDetalle(new AsientoContableDetalle(l.getString("key_cuenta_contable"),
                    "Anulación: " + l.optString("descripcion", l.optString("glosa", "")),
                    eraDebe ? "haber" : "debe", monto, eraDebe ? debeMe : haberMe, tags));
        }
        return asiento.enviar().getJSONObject("data");
    }

    // ---------- utilidades ----------

    /** Las keys se concatenan en SQL (estilo del servicio): solo se aceptan letras, números y guiones. */
    static String key(String value, String nombre) throws Exception {
        if (value == null || !value.matches("[A-Za-z0-9-]{1,64}")) {
            throw new Exception("Falta o no es válido: " + nombre);
        }
        return value;
    }

    static String cuentaAjuste(String key_empresa, String key_ajuste) {
        JSONObject cuenta = ContaHook.getAjusteEmpresa(key_empresa, key_ajuste);
        String key = cuenta == null ? "" : cuenta.optString("key", "");
        return key.isEmpty() ? null : key;
    }

    static BigDecimal dec(JSONObject o, String campo) {
        if (o.isNull(campo) || !o.has(campo)) {
            return BigDecimal.ZERO;
        }
        return new BigDecimal(o.get(campo).toString());
    }

    static BigDecimal consultaNumero(ConectInstance conectInstance, String consulta) throws Exception {
        JSONObject r = conectInstance.ejecutarConsultaObject(consulta);
        return r == null ? BigDecimal.ZERO : new BigDecimal(r.get("n").toString());
    }

    static BigDecimal monto(BigDecimal cantidad, BigDecimal precio) {
        return cantidad.multiply(precio).setScale(2, RoundingMode.HALF_UP);
    }
}
