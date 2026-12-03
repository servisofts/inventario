package Component;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.sql.SQLException;

import org.json.JSONArray;
import org.json.JSONObject;

import Component.Operations.VentaCaja;
import Component.Operations.CompraRapida;
import Component.Operations.ReduccionInventario;
import Component.Operations.VentaRapida;
import Component.Operations.TraspasoInventario;
import Models.TipoMovimientoCardex;
import Servisofts.SConfig;
import Servisofts.SPGConect;
import Servisofts.SPGConectInstance;
import Servisofts.SUtil;
import Servisofts.Contabilidad.Contabilidad;
import Util.ConectInstance;
import Servisofts.Server.SSSAbstract.SSSessionAbstract;
import Servisofts.SocketCliente.SocketCliente;

public class Modelo {
    public static final String COMPONENT = "modelo";

    public static void onMessage(JSONObject obj, SSSessionAbstract session) {
        switch (obj.getString("type")) {
            case "getAll":
                getAll(obj, session);
                break;
            case "getAllStock":
                getAllStock(obj, session);
                break;
            case "getByKey":
                getByKey(obj, session);
                break;
            case "registro":
                registro(obj, session);
                break;
            case "registro2":
                registro2(obj);
                break;
            case "editar":
                editar(obj, session);
                break;
            case "buscarIngredientes":
                buscarIngredientes(obj, session);
                break;
            case "procesar":
                procesar(obj, session);
                break;
            case "getCarrito":
                getCarrito(obj, session);
                break;
            case "addStock":
                addStock(obj, session);
                break;
            case "getAllProductos":
                getAllProductos(obj, session);
                break;
            case "compraCaja":
                compraCaja(obj, session);
                break;
            case "ventaCaja":
                ventaCaja(obj, session);
                break;
            case "anularVenta":
                anular(obj, session, "venta");
                break;
            case "anularCompra":
                anular(obj, session, "compra");
                break;
            case "compraRapida":
                compraRapida(obj, session);
                break;
            case "ventaRapida":
                ventaRapida(obj, session);
                break;
            case "producir":
                producir(obj, session);
                break;
            case "descomponer":
                descomponer(obj, session);
                break;
            case "getPadres":
                getPadres(obj, session);
                break;
            case "traspaso_inventario":
                traspaso_inventario(obj, session);
                break;
            case "reduccion_inventario":
                reduccion_inventario(obj, session);
                break;
        }
    }

    public static double getStock(String key_modelo, String key_sucursal) {
        try {
            String consulta = "select get_stock_modelo_sucursal('" + key_modelo + "', '" + key_sucursal + "') as json";
            String a = SPGConect.ejecutarConsultaString(consulta);
            return Double.parseDouble(a);
        } catch (Exception e) {
            e.printStackTrace();
            return 0;
        }
    }

    public static void descomponer(JSONObject obj, SSSessionAbstract session) {
        SPGConectInstance conectInstance = new SPGConectInstance(SConfig.getJSON("data_base"));

        try {
            conectInstance.Transacction();
            String key_sucursal = obj.getString("key_sucursal");
            String key_almacen = obj.getString("key_almacen");
            String key_modelo = obj.getString("key_modelo");
            double cantidad_producir = obj.getDouble("cantidad");
            JSONObject modeloProducto = Modelo.getByKey(key_modelo);
            JSONObject ingredientesReal = Ingrediente.getAll(key_modelo);
            JSONObject almacen = Almacen.getByKey(key_almacen);
            if (almacen == null || almacen.isEmpty()) {
                obj.put("estado", "error");
                obj.put("error", "No se encontro el almacen");
                return;
            }

            JSONObject ingredientes = obj.getJSONObject("data");
            JSONArray failed = new JSONArray();
            JSONArray ingredienteOk = new JSONArray();
            if (ingredientesReal != null && !ingredientesReal.isEmpty())
                for (int i = 0; i < JSONObject.getNames(ingredientesReal).length; i++) {
                    String key_ingrediente = JSONObject.getNames(ingredientesReal)[i];
                    JSONObject ingrediente = ingredientes.getJSONObject(key_ingrediente);

                    if (ingrediente == null || ingrediente.isEmpty()) {
                        if (ingredientesReal.getJSONObject(key_ingrediente).optBoolean("is_required") == true) {
                            obj.put("estado", "error");
                            obj.put("error", "Falta ingrediente "
                                    + ingredientesReal.getJSONObject(key_ingrediente).optString("descripcion"));
                            return;
                        } else {
                            continue;
                        }
                    }

                    double cantidad_ingrediente_solicitada = 0;
                    for (int j = 0; j < ingrediente.getJSONArray("modelo_ingrediente").length(); j++) {
                        JSONObject modelo_ingrediente = ingrediente.getJSONArray("modelo_ingrediente").getJSONObject(j);
                        JSONObject modelo = Modelo.getByKey(modelo_ingrediente.getString("key_modelo"));
                        double cantidad_ingrediente = modelo_ingrediente.optDouble("cantidad", 0) * cantidad_producir;
                        cantidad_ingrediente_solicitada += cantidad_ingrediente;
                        double stock = getStock(modelo.getString("key"), key_sucursal);
                        if (stock < cantidad_ingrediente) {
                            failed.put(modelo);
                        } else {
                            modelo.put("cantidad", cantidad_ingrediente);
                            ingredienteOk.put(modelo);
                        }
                    }
                    if (ingredientesReal.getJSONObject(key_ingrediente).optBoolean("is_required") == true) {
                        if (cantidad_ingrediente_solicitada < (ingredientesReal.getJSONObject(key_ingrediente)
                                .optDouble("cantidad") * cantidad_producir)) {
                            obj.put("estado", "error");
                            obj.put("error", "Ingredientes incompletos para " + ingrediente.optString("descripcion"));
                            return;
                        }
                    }
                    if (cantidad_ingrediente_solicitada > (ingredientesReal.getJSONObject(key_ingrediente)
                            .optDouble("cantidad") * cantidad_producir)) {
                        obj.put("estado", "error");
                        obj.put("error", "Demasiados ingredientes para " + ingrediente.optString("descripcion"));
                        return;
                    }
                }

            if (failed.length() > 0) {
                obj.put("estado", "error");
                obj.put("error", "Ingredientes insuficientes en stock");
                obj.put("data_error", failed);
                return;
            }

            JSONObject send = new JSONObject();
            send.put("key_usuario", obj.getString("key_usuario"));
            send.put("key_almacen", key_almacen);

            double gasto = 0;
            for (int i = 0; i < ingredienteOk.length(); i++) {
                JSONObject modelo = ingredienteOk.getJSONObject(i);
                JSONArray productos = getProductosInventario(conectInstance, modelo.getString("key"), key_sucursal);
                double cantidadCompra = modelo.optDouble("cantidad", 0);

                for (int j = 0; j < productos.length(); j++) {
                    JSONObject producto_ = productos.getJSONObject(j);
                    // Realizar las operaciones necesarias con cada producto
                    if (cantidadCompra <= 0)
                        break;

                    gasto += producto_.optDouble("precio_compra", 0);
                    double descuento = 0;
                    if (producto_.optDouble("cantidad", 0) > cantidadCompra) {
                        descuento = cantidadCompra;
                    } else {
                        descuento = producto_.optDouble("cantidad", 0);
                    }
                    cantidadCompra -= descuento;

                    JSONObject movimiento = InventarioCardex.CrearMovimiento(
                            producto_.getString("key"),
                            TipoMovimientoCardex.egreso_produccion,
                            descuento * -1,
                            key_almacen,
                            obj.getString("key_usuario"));
                    SPGConect.insertObject("inventario_cardex", movimiento);
                }
            }

            JSONObject producto = new JSONObject();
            producto.put("key_usuario", obj.getString("key_usuario"));
            producto.put("descripcion", modeloProducto.optString("descripcion"));
            producto.put("observacion", modeloProducto.optString("observacion"));
            producto.put("key_modelo", key_modelo);
            producto.put("codigo", "XXXX");
            producto.put("nombre", modeloProducto.optString("descripcion"));
            producto.put("cantidad", cantidad_producir);
            producto.put("precio_compra", gasto);

            send.put("data", producto);

            Producto.registro(send, null);

            conectInstance.commit();
            obj.put("estado", "exito");
        } catch (Exception e) {
            e.printStackTrace();
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            conectInstance.rollback();
        } finally {
            conectInstance.close();
        }
    }

    public static void producir(JSONObject obj, SSSessionAbstract session) {
        SPGConectInstance conectInstance = new SPGConectInstance(SConfig.getJSON("data_base"));

        try {
            conectInstance.Transacction();
            String key_sucursal = obj.getString("key_sucursal");
            String key_almacen = obj.getString("key_almacen");
            String key_modelo = obj.getString("key_modelo");
            double cantidad_producir = obj.getDouble("cantidad");

            // JSONObject sucursal = SocketCliente.sendSinc("empresa", new
            // JSONObject().put("component", "sucursal").put("type", "getByKey").put("key",
            // key_sucursal));
            // sucursal = sucursal.getJSONObject("data");
            JSONObject modeloProducto = Modelo.getByKey(key_modelo);
            JSONObject ingredientesReal = Ingrediente.getAll(key_modelo);
            JSONObject almacen = Almacen.getByKey(key_almacen);

            if (almacen == null || almacen.isEmpty()) {
                obj.put("estado", "error");
                obj.put("error", "No se encontro el almacen");
                return;
            }

            JSONObject ingredientes = obj.getJSONObject("data");
            JSONArray failed = new JSONArray();
            JSONArray ingredienteOk = new JSONArray();
            if (ingredientesReal != null && !ingredientesReal.isEmpty())
                for (int i = 0; i < JSONObject.getNames(ingredientesReal).length; i++) {
                    String key_ingrediente = JSONObject.getNames(ingredientesReal)[i];
                    JSONObject ingrediente = ingredientes.getJSONObject(key_ingrediente);

                    if (ingrediente == null || ingrediente.isEmpty()) {
                        if (ingredientesReal.getJSONObject(key_ingrediente).optBoolean("is_required") == true) {
                            obj.put("estado", "error");
                            obj.put("error", "Falta ingrediente "
                                    + ingredientesReal.getJSONObject(key_ingrediente).optString("descripcion"));
                            return;
                        } else {
                            continue;
                        }
                    }

                    double cantidad_ingrediente_solicitada = 0;
                    for (int j = 0; j < ingrediente.getJSONArray("modelo_ingrediente").length(); j++) {
                        JSONObject modelo_ingrediente = ingrediente.getJSONArray("modelo_ingrediente").getJSONObject(j);
                        JSONObject modelo = Modelo.getByKey(modelo_ingrediente.getString("key_modelo"));

                        double cantidad_ingrediente = modelo_ingrediente.optDouble("cantidad", 0) * cantidad_producir;

                        cantidad_ingrediente_solicitada += cantidad_ingrediente;

                        double stock = getStock(modelo.getString("key"), key_sucursal);

                        if (stock < cantidad_ingrediente) {
                            failed.put(modelo);
                        } else {
                            modelo.put("cantidad", cantidad_ingrediente);
                            ingredienteOk.put(modelo);
                        }

                    }
                    if (ingredientesReal.getJSONObject(key_ingrediente).optBoolean("is_required") == true) {
                        if (cantidad_ingrediente_solicitada < (ingredientesReal.getJSONObject(key_ingrediente)
                                .optDouble("cantidad") * cantidad_producir)) {
                            obj.put("estado", "error");
                            obj.put("error", "Ingredientes incompletos para " + ingrediente.optString("descripcion"));
                            return;
                        }
                    }

                    if (cantidad_ingrediente_solicitada > (ingredientesReal.getJSONObject(key_ingrediente)
                            .optDouble("cantidad") * cantidad_producir)) {
                        obj.put("estado", "error");
                        obj.put("error", "Demasiados ingredientes para " + ingrediente.optString("descripcion"));
                        return;
                    }

                }

            if (failed.length() > 0) {
                obj.put("estado", "error");
                obj.put("error", "Ingredientes insuficientes en stock");
                obj.put("data_error", failed);
                return;
            }

            JSONObject send = new JSONObject();
            send.put("key_usuario", obj.getString("key_usuario"));
            send.put("key_almacen", key_almacen);

            double gasto = 0;
            for (int i = 0; i < ingredienteOk.length(); i++) {
                JSONObject modelo = ingredienteOk.getJSONObject(i);
                JSONArray productos = getProductosInventario(conectInstance, modelo.getString("key"), key_sucursal);
                double cantidadCompra = modelo.optDouble("cantidad", 0);

                for (int j = 0; j < productos.length(); j++) {
                    JSONObject producto_ = productos.getJSONObject(j);
                    // Realizar las operaciones necesarias con cada producto
                    if (cantidadCompra <= 0)
                        break;

                    gasto += producto_.optDouble("precio_compra", 0);
                    double descuento = 0;
                    if (producto_.optDouble("cantidad", 0) > cantidadCompra) {
                        descuento = cantidadCompra;
                    } else {
                        descuento = producto_.optDouble("cantidad", 0);
                    }
                    cantidadCompra -= descuento;

                    JSONObject movimiento = InventarioCardex.CrearMovimiento(
                            producto_.getString("key"),
                            TipoMovimientoCardex.egreso_produccion,
                            descuento * -1,
                            key_almacen,
                            obj.getString("key_usuario"));
                    conectInstance.insertObject("inventario_cardex", movimiento);
                }
            }

            if (gasto <= 0) {
                gasto = modeloProducto.optDouble("precio_compra", 0);
            }

            JSONObject producto = new JSONObject();
            producto.put("key_usuario", obj.getString("key_usuario"));
            producto.put("descripcion", modeloProducto.optString("descripcion"));
            producto.put("observacion", modeloProducto.optString("observacion"));
            producto.put("key_modelo", key_modelo);
            producto.put("codigo", "XXXX");
            producto.put("nombre", modeloProducto.optString("descripcion"));
            producto.put("cantidad", cantidad_producir);
            producto.put("precio_compra", gasto);

            send.put("data", producto);
            send.put("ingredientes", ingredienteOk);

            Producto.registro1(send, conectInstance);

            conectInstance.commit();
            obj.put("estado", "exito");
        } catch (Exception e) {
            e.printStackTrace();
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            conectInstance.rollback();
        } finally {
            conectInstance.close();
        }
    }

    public static JSONObject buscarIgrediente(String key_modelo, JSONArray productos) {
        JSONObject producto;
        for (int i = 0; i < productos.length(); i++) {
            producto = productos.getJSONObject(i);
            if (producto.getString("key_modelo").equals(key_modelo)) {
                JSONObject producto_ = new JSONObject(producto.toString());
                productos.remove(i);
                return producto_;
            }
        }
        return null;
    }

    public static JSONArray getProductosInventario(SPGConectInstance conectInstance, String key_modelo,
            String key_sucursal) {

        try {
            String consulta = "select array_to_json(array_agg(tabla.*))::json as json \n" +
                    "from ( \n" +
                    "select producto.key, \n" +
                    "  sum(inventario_cardex.cantidad) as cantidad, \n" +
                    "  sum(producto.precio_compra) as precio_compra, \n" +
                    "  sum(producto.precio_compra) / sum(inventario_cardex.cantidad) as precio_compra_unitario \n" +
                    "from producto, \n" +
                    "  inventario_cardex, \n" +
                    "  almacen \n" +
                    "where producto.key_modelo = '" + key_modelo + "' \n" +
                    "  and inventario_cardex.key_producto = producto.key \n" +
                    "  and inventario_cardex.estado > 0 \n" +
                    "  and inventario_cardex.key_almacen = almacen.key \n" +
                    "  and almacen.estado > 0 \n" +
                    "  and producto.estado > 0 \n" +
                    "  and almacen.key_sucursal = '" + key_sucursal + "' \n" +
                    "  and inventario_cardex.cantidad > 0  \n" +
                    "group by producto.key \n" +
                    "    order by producto.fecha_on asc \n" +
                    ") tabla";
            return conectInstance.ejecutarConsultaArray(consulta);
        } catch (SQLException e) {
            // TODO Auto-generated catch block
            e.printStackTrace();
            return null;
        }
    }

    public static void getCarrito(JSONObject obj, SSSessionAbstract session) {

        try {
            String consulta = "select array_to_json(array_Agg(tabla.*)) as json from (\n" +
                    "    select to_json(tipo_producto.*) as tipo_producto, \n" +
                    "    to_json(modelo.*) as modelo, \n" +
                    "    sum(producto.cantidad) as cantidad \n" +
                    "    from modelo, \n" +
                    "    almacen, \n" +
                    "    producto, \n" +
                    "    tipo_producto \n" +
                    "    where tipo_producto.key = modelo.key_tipo_producto \n" +
                    "    and almacen.key_sucursal = '" + obj.getString("key_sucursal") + "' \n" +
                    "    and almacen.is_venta = true \n" +
                    "    and producto.key_almacen = almacen.key \n" +
                    "    and almacen.estado > 0 \n" +
                    "    and producto.estado > 0 \n" +
                    "    and producto.cantidad > 0 \n" +
                    "    and modelo.key = producto.key_modelo \n" +
                    "    group by modelo.key, \n" +
                    "    tipo_producto.key \n" +
                    ") tabla";
            JSONArray json = SPGConect.ejecutarConsultaArray(consulta);
            obj.put("estado", "exito");
            obj.put("data", json);
        } catch (SQLException e) {
            // TODO Auto-generated catch block
            e.printStackTrace();
            obj.put("estado", "error");
            obj.put("error", e.getLocalizedMessage());
        }
    }

    public static void procesar(JSONObject obj, SSSessionAbstract session) {
        SPGConectInstance conectInstance = new SPGConectInstance(SConfig.getJSON("data_base"));
        try {
            conectInstance.Transacction();

            JSONArray pendientes = buscarIngredientesPendientes(obj);
            if (pendientes.length() > 0) {
                obj.put("estado", "error");
                obj.put("error", "Productos Pendientes");
                obj.put("data", pendientes);
                closeConectInstance(conectInstance);
                return;
            }

            // Producto que se va a crear
            JSONObject productoNew = Modelo.getByKey(obj.getString("key_modelo"));
            productoNew.put("key", SUtil.uuid());
            productoNew.put("fecha_on", SUtil.now());
            productoNew.put("estado", 1);
            productoNew.put("key_almacen", obj.getString("key_almacen"));
            productoNew.put("key_modelo", obj.getString("key_modelo"));
            productoNew.put("cantidad", obj.getDouble("cantidad"));

            JSONArray productoIngredientes = procesarIngredientes(conectInstance, obj, productoNew);

            conectInstance.insertObject("producto", productoNew);
            conectInstance.insertArray("producto_ingrediente", productoIngredientes);

            // Hacer la Contabilidad

            conectInstance.commit();

            obj.put("data", productoNew);
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
            rollbackConectInstance(conectInstance);
        } finally {
            closeConectInstance(conectInstance);
        }
    }

    private static JSONArray buscarIngredientesPendientes(JSONObject obj)
            throws SQLException {
        String consulta = "select array_to_json(array_agg(tabla.*))::json as json \n" +
                "from ( \n" +
                "select modelo_ingrediente.key_modelo_ingrediente, \n" +
                "       sum(modelo_ingrediente.cantidad) as cantidad_ingredientes_requeridos, \n" +
                "( \n" +
                "    select sum(producto.cantidad) \n" +
                "    from producto, almacen \n" +
                "    where producto.key_modelo = modelo_ingrediente.key_modelo_ingrediente \n" +
                "    and producto.key_almacen = almacen.key \n" +
                "    and almacen.estado > 0 \n" +
                "    and almacen.key_sucursal = '" + obj.getString("key_sucursal") + "' \n" +
                "    and producto.estado > 0 \n" +
                ")as cantidad_ingredientes_disponibles \n" +
                "from modelo, \n" +
                "     modelo_ingrediente \n" +
                "where modelo.key = '" + obj.getString("key_modelo") + "' \n" +
                "  and modelo_ingrediente.key_modelo = modelo.key \n" +
                "  and modelo.estado > 0  \n" +
                "  and modelo_ingrediente.estado > 0  \n" +
                "group by modelo_ingrediente.key_modelo_ingrediente \n" +
                ") tabla \n" +
                "where tabla.cantidad_ingredientes_disponibles < tabla.cantidad_ingredientes_requeridos";
        return SPGConect.ejecutarConsultaArray(consulta);
    }

    private static JSONArray procesarIngredientes(SPGConectInstance conectInstance, JSONObject obj,
            JSONObject productoNew) throws SQLException {

        BigDecimal precioCompraProductoNew = BigDecimal.ZERO;
        double cantidadProductoNew = productoNew.getDouble("cantidad");

        JSONObject ingredientesModelo = ModeloIngrediente.getAll(obj.getString("key_modelo"));
        JSONArray productoIngredientes = new JSONArray();

        if (ingredientesModelo == null || ingredientesModelo.isEmpty()) {
            productoNew.put("precio_compra", precioCompraProductoNew);
            return productoIngredientes;
        }

        JSONObject ingredienteModelo;
        BigDecimal precioCompraIngredienteNew = BigDecimal.ZERO;
        BigDecimal precioCompraProductoInventario = BigDecimal.ZERO;
        BigDecimal precioCompraUnitarioProductoInventario = BigDecimal.ZERO;
        for (int i = 0; i < JSONObject.getNames(ingredientesModelo).length; i++) {

            ingredienteModelo = ingredientesModelo.getJSONObject(JSONObject.getNames(ingredientesModelo)[i]);

            JSONArray productosInventario = getProductosInventario(conectInstance,
                    ingredienteModelo.getString("key_modelo_ingrediente"), obj.getString("key_sucursal"));
            JSONObject productoInventario;

            double cantidadTotalIngredienteNew = ingredienteModelo.getDouble("cantidad") * cantidadProductoNew;
            double cantidad = cantidadTotalIngredienteNew;
            double cantidadIngredienteUsado;
            double cantidadProductoInventario;
            int j = 0;
            while (cantidad > 0) {
                productoInventario = productosInventario.getJSONObject(j);
                j++;

                JSONObject ingredienteNew = new JSONObject();
                cantidadIngredienteUsado = .0;
                cantidadProductoInventario = productoInventario.getDouble("cantidad");
                precioCompraProductoInventario = new BigDecimal(productoInventario.get("precio_compra") + "");
                precioCompraUnitarioProductoInventario = new BigDecimal(
                        productoInventario.get("precio_compra_unitario") + "");

                // Actualizo el Producto del Invetario
                if (cantidad <= cantidadProductoInventario) {
                    cantidadIngredienteUsado = cantidad;
                    cantidad = 0;
                } else {
                    cantidadIngredienteUsado = cantidadProductoInventario;
                    cantidad -= cantidadIngredienteUsado;
                }
                // Calculo Datos para el Ingrediente Nuevo
                precioCompraIngredienteNew = precioCompraUnitarioProductoInventario
                        .multiply(BigDecimal.valueOf(cantidadIngredienteUsado));

                // Calculo Datos para Actualizar el Producto del Inventario
                cantidadProductoInventario -= cantidadIngredienteUsado;
                precioCompraProductoInventario = precioCompraProductoInventario.subtract(precioCompraIngredienteNew,
                        MathContext.DECIMAL128);
                productoInventario.put("cantidad", cantidadProductoInventario);
                productoInventario.put("precio_compra", precioCompraProductoInventario.toString());
                conectInstance.editObject("producto", productoInventario);

                ingredienteNew.put("key", SUtil.uuid());
                ingredienteNew.put("key_producto", productoNew.getString("key"));
                ingredienteNew.put("key_usuario", obj.getString("key_usuario"));
                ingredienteNew.put("key_producto_ingrediente", productoInventario.getString("key"));
                ingredienteNew.put("cantidad", cantidadIngredienteUsado);
                ingredienteNew.put("precio_compra", precioCompraIngredienteNew.toString());
                ingredienteNew.put("fecha_on", SUtil.now());
                ingredienteNew.put("estado", 1);
                ingredienteNew.put("tipo", "ingreso");
                productoIngredientes.put(ingredienteNew);

                precioCompraProductoNew = precioCompraProductoNew.add(precioCompraIngredienteNew);
            }
        }

        productoNew.put("precio_compra", precioCompraProductoNew);
        return productoIngredientes;
    }

    // todo ver como sacar esto de aca
    private static void rollbackConectInstance(SPGConectInstance conectInstance) {
        try {
            conectInstance.rollback();
        } catch (Exception e1) {

        }
    }

    private static void closeConectInstance(SPGConectInstance conectInstance) {
        try {
            conectInstance.getConexion().close();
        } catch (Exception e1) {

        }
    }

    public static void buscarIngredientes(JSONObject obj, SSSessionAbstract session) {
        try {
            String consulta = "" +
                    "select array_to_json(array_agg(tabla.*))::json as json  \n" +
                    "from(  \n" +
                    "select almacen.key as key_almacen, \n" +
                    "producto.key_modelo, \n" +
                    "modelo.key_tipo_producto, \n" +
                    "modelo.descripcion as modelo, \n" +
                    "almacen.descripcion,   \n" +
                    "sum(producto.cantidad) as cantidad   \n" +
                    "from producto,   \n" +
                    "modelo,   \n" +
                    "almacen   \n" +
                    "where producto.estado > 0   \n" +
                    "and almacen.estado > 0   \n" +
                    "and modelo.key = producto.key_modelo   \n" +
                    "and almacen.key = producto.key_almacen   \n" +
                    "and almacen.key_sucursal = '" + obj.getString("key_sucursal") + "'   \n" +
                    "and producto.cantidad > 0   \n" +
                    "and producto.key_modelo in (   \n" +
                    "select modelo.key   \n" +
                    "from modelo   \n" +
                    "where modelo.key in (   \n" +
                    "SELECT modelo_ingrediente.key_modelo_ingrediente   \n" +
                    "FROM  modelo_ingrediente   \n" +
                    "where modelo_ingrediente.estado > 0   \n" +
                    "and modelo_ingrediente.key_modelo = '" + obj.getString("key_modelo") + "'   \n" +
                    ")	   \n" +
                    ")   \n" +
                    "group by almacen.key,   \n" +
                    "almacen.descripcion,  \n" +
                    "producto.key_modelo, modelo.descripcion, modelo.key_tipo_producto \n" +
                    ") tabla  ";

            JSONArray data = SPGConect.ejecutarConsultaArray(consulta);
            obj.put("data", data);
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        }
    }

    public static void getAll(JSONObject obj, SSSessionAbstract session) {
        try {
            String consulta = "select get_all('" + COMPONENT + "') as json";
            if (obj.has("key_empresa")) {
                consulta = "select get_modelos('" + obj.get("key_empresa") + "') as json";
            }
            JSONObject data = SPGConect.ejecutarConsultaObject(consulta);
            obj.put("data", data);
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        }
    }

    public static JSONObject getByDescripcion(String descripcion) {
        try {
            String consulta = "select get_by_key('" + COMPONENT + "', 'descripcion', '" + descripcion + "') as json";
            return SPGConect.ejecutarConsultaObject(consulta);
        } catch (Exception e) {
            return null;

        }
    }

    public static void getByKey(JSONObject obj, SSSessionAbstract session) {
        try {
            String consulta = "select get_by_key('" + COMPONENT + "', '" + obj.getString("key") + "') as json";
            JSONObject data = SPGConect.ejecutarConsultaObject(consulta);
            obj.put("data", data);
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        }
    }

    public static JSONObject getPadres(JSONObject obj, SSSessionAbstract session) {
        return getPadres(obj.getString("key_modelo"));
    }

    public static JSONObject getPadres(String key_modelo) {
        try {
            String consulta = "select get_all_modelos_padres('" + key_modelo + "') as json";
            return SPGConect.ejecutarConsultaObject(consulta);
        } catch (Exception e) {
            e.printStackTrace();
            return null;
        }
    }

    public static JSONObject getByKey(String key) {
        try {
            String consulta = "select get_by_key('" + COMPONENT + "', '" + key + "') as json";
            return SPGConect.ejecutarConsultaObject(consulta);
        } catch (Exception e) {
            e.printStackTrace();
            return null;
        }
    }

    public static void registro(JSONObject obj, SSSessionAbstract session) {
        try {
            JSONObject data = obj.getJSONObject("data");
            data.put("key", SUtil.uuid());
            data.put("estado", 1);
            data.put("fecha_on", SUtil.now());
            data.put("key_usuario", obj.getString("key_usuario"));
            SPGConect.insertArray(COMPONENT, new JSONArray().put(data));
            obj.put("data", data);
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        }
    }

    public static void registro2(JSONObject obj) {
        try {
            JSONObject data = obj.getJSONObject("data");
            data.put("key", SUtil.uuid());
            data.put("estado", 1);
            data.put("fecha_on", SUtil.now());
            data.put("key_usuario", obj.getString("key_usuario"));
            SPGConect.insertArray(COMPONENT, new JSONArray().put(data));
            obj.put("data", data);
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        }
    }

    public static void editar(JSONObject obj, SSSessionAbstract session) {
        try {
            JSONObject data = obj.getJSONObject("data");
            SPGConect.editObject(COMPONENT, data);
            obj.put("data", data);
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        }
    }

    public static void editar2(JSONObject obj) {
        try {
            JSONObject data = obj.getJSONObject("data");
            SPGConect.editObject(COMPONENT, data);
            obj.put("data", data);
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        }
    }

    public static void getAllStock(JSONObject obj, SSSessionAbstract session) {
        try {
            if (!obj.has("key_empresa")) {
                obj.put("estado", "error");
                return;
            }
            String consulta = "select get_modelos_con_stock('" + obj.getString("key_empresa") + "') as json";

            if (obj.has("key_almacen")) {
                String key_almacen = obj.getString("key_almacen");
                consulta = "select get_modelos_con_stock('" + obj.getString("key_empresa") + "', '"
                        + key_almacen + "') as json";
            }

            if (obj.has("key_sucursal") && !obj.optString("key_sucursal").equals("")) {
                String key_sucursal = obj.getString("key_sucursal");
                consulta = "select get_modelos_con_stock_sucursal('" + obj.getString("key_empresa") + "', '"
                        + key_sucursal + "') as json";
            }

            JSONArray data = SPGConect.ejecutarConsultaArray(consulta);
            obj.put("data", data);
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        }
    }

    public static void addStock(JSONObject obj, SSSessionAbstract session) {
        try {
            JSONObject data = obj.getJSONObject("data");
            obj.put("data", data);
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        }
    }

    public static void getAllProductos(JSONObject obj, SSSessionAbstract session) {
        try {
            String key_modelo = obj.getString("key_modelo");
            JSONArray data = SPGConect
                    .ejecutarConsultaArray("select modelo_getallproductos('" + key_modelo + "') as json");
            obj.put("data", data);
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        }
    }

    public void compraRecursiva(JSONObject producto, ConectInstance conectInstance) {

    }

    /**
     * Neto (sin impuestos incluidos) de cada línea de una compra según el catálogo de impuestos de contabilidad
     * (impuesto/calcular, developers/modulos/impuestos-plan.md). null si la empresa no tiene catálogo.
     * El total de la línea se arma igual que en el asiento de compra: cantidad × precio_unitario_base − descuento.
     */
    static JSONArray netosCompra(String key_empresa, JSONArray detalle, boolean facturar) throws Exception {
        JSONArray lineas = new JSONArray();
        for (int i = 0; i < detalle.length(); i++) {
            JSONObject d = detalle.getJSONObject(i);
            double total = d.getDouble("cantidad") * d.getDouble("precio_unitario_base") - d.optDouble("descuento", 0);
            JSONObject linea = new JSONObject().put("key", String.valueOf(i)).put("total", Math.round(total * 100.0) / 100.0);
            // Impuesto de compra del modelo, si no el del tipo de producto (fase 2); vacío = el por defecto.
            JSONObject modelo = d.has("key_modelo") ? Modelo.getByKey(d.getString("key_modelo")) : null;
            String key_impuesto = modelo == null || modelo.isNull("key_impuesto_compra") ? "" : modelo.optString("key_impuesto_compra", "");
            if (key_impuesto.isEmpty() && modelo != null) {
                JSONObject tipo = TipoProducto.getByKey(modelo.getString("key_tipo_producto"));
                key_impuesto = tipo == null || tipo.isNull("key_impuesto_compra") ? "" : tipo.optString("key_impuesto_compra", "");
            }
            if (!key_impuesto.isEmpty())
                linea.put("key_impuesto", key_impuesto);
            lineas.put(linea);
        }
        JSONObject resp = SocketCliente.sendSinc("contabilidad", new JSONObject()
                .put("component", "impuesto").put("type", "calcular").put("key_empresa", key_empresa)
                .put("data", new JSONObject().put("aplica", "compra").put("facturar", facturar).put("detalle", lineas)));
        if (resp == null || !"exito".equals(resp.optString("estado")))
            throw new Exception(resp == null ? "Contabilidad no respondió al calcular los impuestos de la compra."
                    : resp.optString("error", "Error al calcular los impuestos de la compra."));
        JSONObject calc = resp.getJSONObject("data");
        return calc.optBoolean("activo", false) ? calc.getJSONArray("detalle") : null;
    }

    public static void compraCaja(JSONObject obj, SSSessionAbstract session) {
        ConectInstance conectInstance = null;
        try {
            conectInstance = new ConectInstance();
            conectInstance.Transacction();
            JSONObject data = obj.getJSONObject("data");
            JSONObject compra_venta = obj.getJSONObject("data").getJSONObject("compra_venta");
            JSONArray detalle = obj.getJSONObject("data").getJSONArray("detalle");
            String key_almacen = data.getString("key_almacen");
            JSONObject almacen = conectInstance.ejecutarConsultaObject("""
                        select to_json(almacen.*) as json
                        from almacen where  almacen.estado > 0 and almacen.key = '%s'
                        limit 1
                    """.formatted(key_almacen));
            if (almacen == null || almacen.isEmpty()) {
                throw new Exception("No se encontro el almacen");
            }

            double porc_iva = 0;
            if (data.optBoolean("facturar", false)) {
                porc_iva = Contabilidad.getEnviroment(compra_venta.getString("key_empresa"), "IVA")
                        .optDouble("observacion", 0);
            }
            // Empresas con catálogo de impuestos: el costo es el neto de cada línea que calcula contabilidad (el mismo
            // del asiento de compra). Sin catálogo (null), el IVA de enviroment como antes.
            JSONArray netos = netosCompra(compra_venta.getString("key_empresa"), detalle, data.optBoolean("facturar", false));

            // Mercadería en tránsito: el lote se crea con su costo pero sin cardex (sin stock) hasta la recepción
            // (producto/recepcionTransito). Contabilidad la asienta en el ajuste mercaderia_transito.
            boolean en_transito = data.optBoolean("en_transito", false);

            JSONArray productos = new JSONArray();
            for (int i = 0; i < detalle.length(); i++) {
                JSONObject compra_detalle = detalle.getJSONObject(i);
                if (!compra_detalle.has("key_modelo") || !compra_detalle.has("cantidad")
                        || !compra_detalle.has("precio_unitario")) {
                    throw new Exception("El item debe tener key_modelo, cantidad y precio_unitario");
                }
                JSONObject modelo = Modelo.getByKey(compra_detalle.getString("key_modelo"));
                if (modelo == null) {
                    throw new Exception("El modelo con key " + compra_detalle.getString("key_modelo")
                            + " no existe o no es valido");
                }
                compra_detalle.put("modelo", modelo);
                double cantidad = compra_detalle.getDouble("cantidad");
                double precio_unitario_base = compra_detalle.getDouble("precio_unitario_base");
                // Costo unitario = lo que se pagó por la línea (cantidad * precio_unitario_base - descuento,
                // lo mismo que usa compra_venta para el total y contabilidad para el asiento), sin IVA si es
                // facturada, con 6 decimales. Antes usaba precio_unitario redondeado a 2 decimales y el
                // inventario quedaba distinto de la cuenta contable de inventario.
                BigDecimal total_linea = BigDecimal.valueOf(cantidad).multiply(BigDecimal.valueOf(precio_unitario_base))
                        .subtract(BigDecimal.valueOf(compra_detalle.optDouble("descuento", 0)));
                if (netos != null) {
                    total_linea = new BigDecimal(netos.getJSONObject(i).get("neto").toString());
                } else if (data.optBoolean("facturar", false)) {
                    total_linea = total_linea.divide(BigDecimal.ONE.add(BigDecimal.valueOf(porc_iva).movePointLeft(2)),
                            10, RoundingMode.HALF_UP);
                }
                double precio_unitario = cantidad == 0 ? 0
                        : total_linea.divide(BigDecimal.valueOf(cantidad), 6, RoundingMode.HALF_UP).doubleValue();
                JSONObject tipo_producto = TipoProducto.getByKey(modelo.getString("key_tipo_producto"));
                compra_detalle.put("tipo_producto", tipo_producto);
                if (en_transito && !"inventario".equals(tipo_producto.optString("tipo"))) {
                    throw new Exception("Solo los productos de inventario pueden comprarse en tránsito: "
                            + modelo.getString("descripcion"));
                }

                JSONObject producto = new JSONObject();
                producto.put("key", SUtil.uuid());
                producto.put("estado", 1);
                producto.put("fecha_on", SUtil.now());
                producto.put("key_usuario", data.getString("key_usuario"));
                producto.put("key_modelo", compra_detalle.getString("key_modelo"));
                producto.put("precio_compra", precio_unitario);
                producto.put("nombre",
                        modelo.getString("descripcion") + " - " + compra_detalle.optString("detalle", ""));
                producto.put("key_empresa", compra_venta.getString("key_empresa"));
                producto.put("key_compra_venta_detalle", compra_detalle.getString("key"));
                producto.put("fecha_vencimiento", compra_detalle.optString("fecha_vencimiento", null));
                if (en_transito) {
                    producto.put("cantidad_compra", cantidad);
                    producto.put("estado_transito", "en_transito");
                    producto.put("key_almacen_transito", almacen.getString("key"));
                    producto.put("key_compra_venta", compra_venta.getString("key"));
                }
                conectInstance.insertObject("producto", producto);
                producto.put("tipo_producto", tipo_producto);

                if (!en_transito) {
                    JSONObject dataExtra = new JSONObject();
                    dataExtra.put("key_compra_venta", compra_venta.getString("key"));
                    dataExtra.put("key_compra_venta_detalle", compra_detalle.getString("key"));
                    dataExtra.put("precio_unitario_compra", precio_unitario_base);

                    JSONObject cardex = InventarioCardex.CrearMovimiento(
                            producto.getString("key"),
                            TipoMovimientoCardex.ingreso_compra,
                            cantidad,
                            almacen.getString("key"),
                            data.getString("key_usuario"), dataExtra);

                    conectInstance.insertObject("inventario_cardex", cardex);

                    producto.put("cardex", cardex);
                }

                productos.put(producto);
            }
            data.put("productos", productos);

            JSONObject request = new JSONObject();
            request.put("component", "asiento_contable");
            request.put("type", "compra_caja");
            request.put("data", data);
            JSONObject response = SocketCliente.sendSinc("contabilidad", request);
            if (!response.optString("estado").equals("exito")) {
                throw new Exception(response.getString("error"));
            }
            obj.put("data", response.getJSONObject("data"));
            obj.put("estado", "exito");
            conectInstance.commit();
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
            conectInstance.rollback();
        } finally {
            if (conectInstance != null) {
                conectInstance.close();
            }
        }
    }

    /**
     * Mercadería en tránsito al anular una compra: si algún lote ya tiene recepciones, se rechaza (hay que anular
     * primero las recepciones). Movimientos que se compensan en el almacén (una venta y su anulación, tras anular la
     * recepción) no cuentan. Si no, los lotes en tránsito quedan con estado 0. No tienen cardex que revertir: el
     * asiento lo invierte contabilidad por tags.linea = "transito".
     */
    static void anularLotesTransito(ConectInstance conectInstance, String key_compra_venta) throws Exception {
        JSONObject recibidos = conectInstance.ejecutarConsultaObject("""
                    select json_build_object('cantidad', count(*)) as json
                    from producto p
                    where p.key_compra_venta = '%s'
                      and p.estado > 0
                      and p.estado_transito is not null
                      and (p.estado_transito <> 'en_transito'
                           or exists (select 1 from inventario_cardex ic
                                      where ic.key_producto = p.key and ic.estado > 0
                                      group by ic.key_almacen having abs(sum(ic.cantidad)) > 0.000001))
                """.formatted(key_compra_venta));
        if (recibidos != null && recibidos.optInt("cantidad", 0) > 0) {
            throw new Exception("La compra tiene mercadería en tránsito ya recibida. Anule primero las recepciones.");
        }
        conectInstance.ejecutarUpdate("""
                    update producto set estado = 0
                    where key_compra_venta = '%s' and estado > 0 and estado_transito = 'en_transito'
                """.formatted(key_compra_venta));
    }

    public static void anular(JSONObject obj, SSSessionAbstract session, String tipo) {
        ConectInstance conectInstance = null;
        try {
            conectInstance = new ConectInstance();
            conectInstance.Transacction();
            // JSONObject data = obj.getJSONObject("data");
            // JSONObject venta = obj.getJSONObject("data").getJSONObject("compra_venta");
            // String key_sucursal = venta.getString("key_sucursal");

            obj.put("component", "asiento_contable");

            JSONObject compraVenta = obj.optJSONObject("compra_venta");

            String key_compra_venta = obj.optJSONObject("compra_venta").optString("key");

            if (tipo.equals("compra")) {
                Component.Operations.CostoImportacion.exigirSinCostos(conectInstance, key_compra_venta);
                anularLotesTransito(conectInstance, key_compra_venta);
            }

            JSONObject cardex = SPGConect.ejecutarConsultaObject("""
                        select jsonb_object_agg(inventario_cardex.key, to_json(inventario_cardex.*))::json as json
                        from inventario_cardex
                        where inventario_cardex.estado > 0
                        and inventario_cardex.data ->> 'key_compra_venta' = '%s'
                    """.formatted(key_compra_venta));
            JSONArray inventario = new JSONArray();
            for (String key : cardex.keySet()) {
                JSONObject item = cardex.optJSONObject(key);
                if (item == null)
                    continue;

                double cantidad = item.optDouble("cantidad") * -1;

                JSONObject movimiento = InventarioCardex.CrearMovimiento(
                        item.getString("key_producto"),
                        TipoMovimientoCardex.anulacion_venta,
                        cantidad,
                        item.optString("key_almacen"),
                        obj.getString("key_usuario"));
                conectInstance.insertObject("inventario_cardex", movimiento);

                JSONObject producto = Producto.getByKey(item.getString("key_producto"));
                item.put("producto", producto);
                JSONObject modelo = Modelo.getByKey(producto.getString("key_modelo"));
                item.put("modelo", modelo);
                JSONObject tipo_producto = TipoProducto.getByKey(modelo.getString("key_tipo_producto"));
                item.put("tipo_producto", tipo_producto);

                double precio_venta = item.optJSONObject("data").optDouble("precio_unitario_venta", 0);
                double precio_compra = item.optJSONObject("data").optDouble("precio_unitario_compra", 0);

                if (tipo.equals("compra")) {
                    if (tipo_producto.getString("tipo").equals("servicio")) {
                        JSONObject obs3 = new JSONObject();
                        obs3.put("key_cuenta_contable", tipo_producto.getString("key_cuenta_contable_costo"));
                        obs3.put("tipo", "haber");
                        obs3.put("glosa", "Anulando costos de compra modelo: " + modelo.getString("descripcion"));
                        obs3.put("monto", precio_compra * cantidad * -1);
                        obs3.put("facturar", compraVenta.optBoolean("facturar", false));
                        obs3.put("monto_me", 0);
                        inventario.put(obs3);
                    } else {
                        JSONObject obs1 = new JSONObject();
                        obs1.put("key_cuenta_contable", tipo_producto.getString("key_cuenta_contable_costo"));
                        obs1.put("tipo", "haber");
                        obs1.put("glosa", "Anulando costo de " + tipo + " modelo: " + modelo.getString("descripcion"));
                        obs1.put("monto", item.optJSONObject("data").optDouble("costo_unitario", 0) * cantidad);
                        obs1.put("monto_me", 0);
                        inventario.put(obs1);

                        JSONObject obs = new JSONObject();
                        obs.put("key_cuenta_contable", tipo_producto.optString("key_cuenta_contable"));
                        if (!modelo.isNull("key_cuenta_contable_inventario")) {
                            obs.put("key_cuenta_contable", modelo.getString("key_cuenta_contable_inventario"));
                        }

                        System.out.println("compra");
                        System.out.println(obs1);
                        obs.put("tipo", "haber");
                        obs.put("glosa", "Anulando inventario de compra modelo: " + modelo.getString("descripcion"));
                        obs.put("monto", precio_compra * cantidad * -1);
                        obs.put("monto_me", 0);
                        inventario.put(obs);
                    }

                } else {
                    JSONObject obs3 = new JSONObject();
                    obs3.put("key_cuenta_contable", tipo_producto.getString("key_cuenta_contable_ganancia"));
                    obs3.put("tipo", "debe");
                    obs3.put("glosa", "Anulando ganancia de venta modelo: " + modelo.getString("descripcion"));
                    obs3.put("monto", precio_venta * cantidad);
                    obs3.put("facturar", compraVenta.optBoolean("facturar", false));
                    obs3.put("monto_me", 0);

                    inventario.put(obs3);

                    if (!tipo_producto.getString("tipo").equals("servicio")) {
                        // Cuando no es servicio vemos los costos del inventario
                        JSONObject obs1 = new JSONObject();
                        obs1.put("key_cuenta_contable", tipo_producto.getString("key_cuenta_contable_costo"));
                        obs1.put("tipo", "haber");
                        obs1.put("glosa", "Anulando costo de " + tipo + " modelo: " + modelo.getString("descripcion"));
                        obs1.put("monto", item.optJSONObject("data").optDouble("costo_unitario", 0) * cantidad);
                        obs1.put("monto_me", 0);
                        inventario.put(obs1);
                        JSONObject obs = new JSONObject();
                        obs.put("key_cuenta_contable", tipo_producto.getString("key_cuenta_contable"));
                        if (!modelo.isNull("key_cuenta_contable_inventario")) {
                            obs.put("key_cuenta_contable", modelo.getString("key_cuenta_contable_inventario"));
                        }
                        obs.put("tipo", "debe");
                        obs.put("glosa", "Anulando inventario de venta modelo: " + modelo.getString("descripcion"));
                        obs.put("monto", item.optJSONObject("data").optDouble("costo_unitario", 0) * cantidad);
                        obs.put("monto_me", 0);
                        System.out.println("casi");
                        System.out.println(obs);
                        inventario.put(obs);
                    }
                }
            }
            JSONArray compraVentaDetalle = obj.getJSONObject("compra_venta").getJSONArray("detalles");
            for (int i = 0; i < compraVentaDetalle.length(); i++) {
                JSONObject item = compraVentaDetalle.getJSONObject(i);
                JSONObject itemData = item.optJSONObject("data");
                if (itemData == null) {
                    itemData = new JSONObject(item.optString("data", "{}"));
                }
                if (!tipo.equals("compra") && itemData.getString("tipo_producto").equals("servicio")) {
                    String consulta = "select _anular_suscriptores_key_compra_venta_detalle('" + item.getString("key")
                            + "') as json";
                    JSONObject resp = SPGConect.ejecutarConsultaObject(consulta);
                }
            }
            System.out.println(compraVentaDetalle);

            obj.put("asiento_inventario", inventario);
            // send.put("key_compra_venta", key_compra_venta);
            // send.put("empresa_tipo_pago", empresaTipoPago );
            JSONObject data = SocketCliente.sendSinc("contabilidad", obj);
            if (!data.optString("estado").equals("exito")) {
                throw new Exception(data.optString("error", "Error al anular la venta en contabilidad"));
            }

            conectInstance.commit();

            obj.put("estado", "exito");

        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
            conectInstance.rollback();
        } finally {
            if (conectInstance != null) {
                conectInstance.close();
            }
        }
    }

    //public static void ventaCaja(JSONObject obj, SSSessionAbstract session) {
    //    ConectInstance conectInstance = null;
    //    try {
    //        conectInstance = new ConectInstance();
    //        conectInstance.Transacction();
    //        JSONObject data = obj.getJSONObject("data");
    //        JSONObject venta = obj.getJSONObject("data").getJSONObject("compra_venta");
    //        String key_sucursal = venta.getString("key_sucursal");
    //        JSONArray detalle = obj.getJSONObject("data").getJSONArray("detalle");
    //        for (int i = 0; i < detalle.length(); i++) {
    //            JSONObject compra_detalle = detalle.getJSONObject(i);
//
    //            if (!compra_detalle.has("key_modelo") || !compra_detalle.has("cantidad")
    //                    || !compra_detalle.has("precio_unitario_base")) {
    //                throw new Exception("El item debe tener key_modelo, cantidad y precio_unitario_base");
    //            }
//
    //            JSONObject modelo = Modelo.getByKey(compra_detalle.getString("key_modelo"));
    //            if (modelo == null) {
    //                throw new Exception("El modelo con key " + compra_detalle.getString("key_modelo")
    //                        + " no existe o no es valido");
    //            }
//
    //            double cantidad = compra_detalle.getDouble("cantidad");
    //            double precio_unitario = compra_detalle.getDouble("precio_unitario_base");
    //            double descuento = compra_detalle.optDouble("descuento", 0);
    //            JSONObject tipo_producto = TipoProducto.getByKey(modelo.getString("key_tipo_producto"));
    //            compra_detalle.put("tipo_producto", tipo_producto);
//
    //            JSONObject dataExtra = new JSONObject();
    //            dataExtra.put("key_compra_venta", venta.getString("key"));
    //            dataExtra.put("key_compra_venta_detalle", compra_detalle.getString("key"));
    //            dataExtra.put("precio_unitario_venta", precio_unitario);
//
    //            switch (tipo_producto.getString("tipo")) {
    //                case "inventario" -> {
    //                    JSONArray arrInsertado = conectInstance.ejecutarConsultaArray(
    //                            "select retirar_productos_por_modelo('" + compra_detalle.getString("key_modelo")
    //                                    + "', '"
    //                                    + key_sucursal + "'," + cantidad + ",'" + venta.getString("key_usuario") + "','"
    //                                    + TipoMovimientoCardex.egreso_venta.name()
    //                                    + "', null, '" + dataExtra.toString() + "') as json");
//
    //                    if (arrInsertado.length() == 0) {
    //                        throw new Exception("No se pudo retirar el producto del inventario");
    //                    }
    //                    BigDecimal cantidadRetirada = BigDecimal.ZERO;
    //                    for (int j = 0; j < arrInsertado.length(); j++) {
    //                        String cantidadStr = arrInsertado.getJSONObject(j).get("cantidad").toString();
    //                        BigDecimal cantidadItem = new BigDecimal(cantidadStr);
//
    //                        cantidadRetirada = cantidadRetirada.add(cantidadItem);
    //                    }
    //                    BigDecimal cantidadNegativa = cantidadRetirada.multiply(BigDecimal.valueOf(-1));
//
    //                    BigDecimal cantidadSolicitada = new BigDecimal(cantidad + ""); // importante si cantidad
    //                                                                                   // es decimal
//
    //                    if (cantidadNegativa.compareTo(cantidadSolicitada) < 0) {
    //                        throw new Exception(
    //                                "No se pudo retirar el producto del inventario, solo quedan " + cantidadRetirada);
    //                    }
    //                    compra_detalle.put("cardex", arrInsertado);
    //                }
//
    //                case "servicio" -> {
    //                    JSONObject producto = new JSONObject();
    //                    producto.put("key", SUtil.uuid());
    //                    producto.put("estado", 1);
    //                    producto.put("fecha_on", SUtil.now());
    //                    producto.put("key_usuario", venta.getString("key_usuario"));
    //                    producto.put("key_modelo", compra_detalle.getString("key_modelo"));
    //                    producto.put("precio", precio_unitario);
    //                    producto.put("nombre", modelo.getString("descripcion"));
    //                    producto.put("key_empresa", tipo_producto.getString("key_empresa"));
    //                    producto.put("key_compra_venta_detalle", compra_detalle.getString("key"));
//
    //                    conectInstance.insertObject("producto", producto);
//
    //                    JSONObject cardex = InventarioCardex.CrearMovimiento(
    //                            producto.getString("key"),
    //                            TipoMovimientoCardex.egreso_venta,
    //                            cantidad * -1,
    //                            venta.optString("key_almacen"),
    //                            venta.getString("key_usuario"), dataExtra);
    //                    cardex.put("precio_compra", precio_unitario);
    //                    conectInstance.insertObject("inventario_cardex", cardex);
    //                    compra_detalle.put("cardex", new JSONArray().put(cardex));
    //                }
    //                case "activo_fijo" -> {
    //                    throw new Exception("Aun no implementados la opcion de vender activos fijos");
    //                }
    //                case "consumible" -> {
    //                    throw new Exception("Aun no implementados la opcion de vender consumibles");
    //                }
    //            }
    //            // System.out.println(tipo_producto);
    //        }
//
    //        JSONObject request = new JSONObject();
    //        request.put("component", "asiento_contable");
    //        request.put("type", "venta_caja");
    //        request.put("data", data);
    //        JSONObject response = SocketCliente.sendSinc("contabilidad", request);
    //        if (!response.optString("estado").equals("exito")) {
    //            throw new Exception(response.getString("error"));
    //        }
    //        obj.put("data", response.getJSONObject("data"));
    //        obj.put("estado", "exito");
    //        conectInstance.commit();
    //    } catch (Exception e) {
    //        obj.put("estado", "error");
    //        obj.put("error", e.getMessage());
    //        e.printStackTrace();
    //        conectInstance.rollback();
    //    } finally {
    //        if (conectInstance != null) {
    //            conectInstance.close();
    //        }
    //    }
    //}

    public static void ventaCaja(JSONObject obj, SSSessionAbstract session) {
        VentaCaja.ventaCaja(obj, session);
    }

    public static void compraRapida(JSONObject obj, SSSessionAbstract session) {
        CompraRapida.compraRapida(obj, session);
    }

    public static void ventaRapida(JSONObject obj, SSSessionAbstract session) {
        VentaRapida.ventaRapida(obj, session);
    }

    public static void traspaso_inventario(JSONObject obj, SSSessionAbstract session) {
        TraspasoInventario.traspaso_inventario(obj, session);
    }
    public static void reduccion_inventario(JSONObject obj, SSSessionAbstract session) {
        ReduccionInventario.reduccion_inventario(obj, session);
    }

}
