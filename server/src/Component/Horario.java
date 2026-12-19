package Component;

import java.util.regex.Pattern;

import org.json.JSONArray;
import org.json.JSONObject;
import Servisofts.SPGConect;
import Servisofts.SUtil;
import Servisofts.Server.SSSAbstract.SSSessionAbstract;

/**
 * Horarios de acceso (catálogo por empresa) que se asignan a un plan (modelo.key_horario) o a una suscripción
 * (suscripcion.key_horario, manda sobre el del plan). Cada horario tiene tolerancia en minutos y franjas por día de
 * la semana (dia ISO: 1 = lunes ... 7 = domingo; varias por día). Un horario sin franjas no restringe.
 */
public class Horario {
    public static final String COMPONENT = "horario";
    private static final Pattern HORA = Pattern.compile("^([01]?\\d|2[0-3]):[0-5]\\d$");

    public static void onMessage(JSONObject obj, SSSessionAbstract session) {
        switch (obj.getString("type")) {
            case "getAll":
                getAll(obj, session);
                break;
            case "getByKey":
                getByKey(obj, session);
                break;
            case "guardar":
                guardar(obj, session);
                break;
            case "anular":
                anular(obj, session);
                break;
        }
    }

    private static String q(String s) {
        return "'" + s.replace("'", "''") + "'";
    }

    public static JSONArray getAll(String key_empresa) throws Exception {
        String s = SPGConect.ejecutarConsultaString("select get_horarios(" + q(key_empresa) + ") as json");
        return s == null ? new JSONArray() : new JSONArray(s);
    }

    public static void getByKey(JSONObject obj, SSSessionAbstract session) {
        try {
            obj.put("data", SPGConect.ejecutarConsultaObject("select get_by_key('" + COMPONENT + "', " + q(obj.getString("key")) + ") as json"));
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        }
    }

    public static void getAll(JSONObject obj, SSSessionAbstract session) {
        try {
            obj.put("data", getAll(obj.getString("key_empresa")));
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        }
    }

    /**
     * Crea o edita un horario con todas sus franjas (las que no vienen se anulan).
     * data: key (al editar), key_empresa, descripcion, tolerancia (min), franjas: [{dia 1-7, hora_inicio "HH:mm", hora_fin "HH:mm"}]
     */
    public static void guardar(JSONObject obj, SSSessionAbstract session) {
        try {
            JSONObject data = obj.getJSONObject("data");
            String key_usuario = obj.optString("key_usuario", "");
            String descripcion = data.optString("descripcion", "").trim();
            if (descripcion.isEmpty()) throw new Exception("Indique el nombre del horario");
            int tolerancia = data.optInt("tolerancia", 0);
            if (tolerancia < 0 || tolerancia > 240) throw new Exception("La tolerancia va de 0 a 240 minutos");

            JSONArray franjas = data.optJSONArray("franjas");
            if (franjas == null) franjas = new JSONArray();
            JSONArray filas = new JSONArray();
            for (int i = 0; i < franjas.length(); i++) {
                JSONObject f = franjas.getJSONObject(i);
                int dia = f.optInt("dia", 0);
                String ini = f.optString("hora_inicio", "").trim(), fin = f.optString("hora_fin", "").trim();
                if (dia < 1 || dia > 7) throw new Exception("Franja " + (i + 1) + ": el día va de 1 (lunes) a 7 (domingo)");
                if (!HORA.matcher(ini).matches() || !HORA.matcher(fin).matches())
                    throw new Exception("Franja " + (i + 1) + ": use horas HH:mm (ej. 06:30)");
                if (ini.equals(fin)) throw new Exception("Franja " + (i + 1) + ": la entrada y la salida son iguales");
                filas.put(new JSONObject().put("dia", dia).put("hora_inicio", ini).put("hora_fin", fin));
            }

            String key = data.optString("key", "");
            String ahora = SUtil.now();
            if (key.isEmpty()) {
                if (data.optString("key_empresa", "").isEmpty()) throw new Exception("Falta key_empresa");
                key = SUtil.uuid();
                SPGConect.insertArray(COMPONENT, new JSONArray().put(new JSONObject()
                        .put("key", key).put("key_usuario", key_usuario).put("fecha_on", ahora).put("estado", 1)
                        .put("key_empresa", data.getString("key_empresa"))
                        .put("descripcion", descripcion).put("tolerancia", tolerancia)));
            } else {
                JSONObject actual = SPGConect.ejecutarConsultaObject("select get_by_key('" + COMPONENT + "', " + q(key) + ") as json");
                if (actual == null || actual.isEmpty()) throw new Exception("No existe el horario " + key);
                SPGConect.editObject(COMPONENT, new JSONObject().put("key", key).put("descripcion", descripcion)
                        .put("tolerancia", tolerancia).put("key_usuario", key_usuario));
                SPGConect.executeUpdate("update horario_franja set estado = 0 where key_horario = " + q(key) + " and estado > 0");
            }
            for (int i = 0; i < filas.length(); i++) {
                filas.getJSONObject(i).put("key", SUtil.uuid()).put("key_usuario", key_usuario).put("fecha_on", ahora)
                        .put("estado", 1).put("key_horario", key);
            }
            if (filas.length() > 0) SPGConect.insertArray("horario_franja", filas);

            JSONObject guardado = null;
            for (Object o : getAll(data.optString("key_empresa", obtenerEmpresa(key)))) {
                if (key.equals(((JSONObject) o).optString("key"))) guardado = (JSONObject) o;
            }
            obj.put("data", guardado == null ? new JSONObject().put("key", key) : guardado);
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        }
    }

    private static String obtenerEmpresa(String key) throws Exception {
        return SPGConect.ejecutarConsultaString("select key_empresa as json from horario where key = " + q(key));
    }

    /** Anula un horario (estado 0). Los planes que lo usan quedan sin restricción de horario. */
    public static void anular(JSONObject obj, SSSessionAbstract session) {
        try {
            String key = obj.getString("key");
            SPGConect.executeUpdate("update horario set estado = 0 where key = " + q(key));
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        }
    }
}
