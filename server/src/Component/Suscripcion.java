package Component;

import org.json.JSONArray;
import org.json.JSONObject;
import Servisofts.SPGConect;
import Servisofts.SUtil;
import Servisofts.Server.SSSAbstract.SSSessionAbstract;

public class Suscripcion {
    public static final String COMPONENT = "suscripcion";

    public static void onMessage(JSONObject obj, SSSessionAbstract session) {
        String type = obj.getString("type");
        switch (type) {
            case "getAll":
                getAll(obj, session);
                break;
            case "getByKey":
                getByKey(obj, session);
                break;
            case "registro":
                registro(obj, session);
                break;
            case "editar":
                editar(obj, session);
                break;
            case "getByKeyCompraVentaDetalle":
                getByKeyCompraVentaDetalle(obj, session);
                break;

            case "getByKeyCliente":
                getByKeyCliente(obj, session);
                break;
            case "editarAcceso":
                editarAcceso(obj, session);
                break;
        }
    }

    public static void getAll(JSONObject obj, SSSessionAbstract session) {
        try {
            String consulta = "select get_all('" + COMPONENT + "') as json";
            JSONObject data = SPGConect.ejecutarConsultaObject(consulta);
            obj.put("data", data);
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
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

    public static void getByKeyCompraVentaDetalle(JSONObject obj, SSSessionAbstract session) {
        try {
            String consulta = "select get_by_key_compra_venta_detalle('" + obj.getString("key_compra_venta_detalle") + "') as json";
            JSONObject data = SPGConect.ejecutarConsultaObject(consulta);
            obj.put("data", data);
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        }
    }

    public static void getByKeyCliente(JSONObject obj, SSSessionAbstract session) {
        try {
            String consulta = "select _get_suscripciones_bycliente('" + obj.getString("key_cliente") + "') as json";
            String jsonString = SPGConect.ejecutarConsultaString(consulta);
            JSONArray data = new JSONArray(jsonString);
            obj.put("data", data);
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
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

    public static void editar(JSONObject obj, SSSessionAbstract session) {
        try {
            JSONObject data = obj.getJSONObject("data");
            data.put("fecha_on", SUtil.now());
            data.put("key_usuario", obj.getString("key_usuario"));
            SPGConect.editObject(COMPONENT, data);
            obj.put("data", data);
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        }
    }

    /**
     * Datos de acceso de una suscripción, sin tocar fecha_on ni el resto: ingresos_consumidos_iniciales (ingresos
     * ya usados antes de S-ERP, cuentan para el límite total del plan) y key_horario (horario elegido; vacío = el
     * del plan). data: key + los campos a cambiar.
     */
    public static void editarAcceso(JSONObject obj, SSSessionAbstract session) {
        try {
            JSONObject data = obj.getJSONObject("data");
            JSONObject edit = new JSONObject().put("key", data.getString("key"));
            if (data.has("ingresos_consumidos_iniciales")) {
                int n = data.optInt("ingresos_consumidos_iniciales", -1);
                if (n < 0) throw new Exception("ingresos_consumidos_iniciales debe ser un entero mayor o igual a 0");
                edit.put("ingresos_consumidos_iniciales", n);
            }
            if (data.has("key_horario")) edit.put("key_horario", data.optString("key_horario", ""));
            if (edit.length() == 1) throw new Exception("Nada que cambiar: mande ingresos_consumidos_iniciales o key_horario");
            SPGConect.editObject(COMPONENT, edit);
            obj.put("data", edit);
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        }
    }

}
