package Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

import org.json.JSONArray;
import org.json.JSONObject;
import Servisofts.SPGConect;
import Servisofts.SUtil;
import Servisofts.Server.SSSAbstract.SSSessionAbstract;

/**
 * Asistencias (ingresos) de los clientes con suscripción.
 *
 * Reglas de acceso por plan (modelo): limite_ingreso (total), ingresos_por_dia, ingresos_por_semana (lunes a
 * domingo) y key_horario; 0 o vacío = sin límite. Se evalúan en la base con acceso_evaluar (ver
 * sql/2026-12-19_planes_control_acceso.sql): vigencia, total, día, semana, horario, en ese orden. El registro usa la
 * primera suscripción vigente que pasa todas (la que vence primero) y, si ninguna pasa, responde error con el motivo.
 */
public class Asistencia {
    public static final String COMPONENT = "asistencia";
    private static final DateTimeFormatter FORMATO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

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
            case "estadoAcceso":
                estadoAcceso(obj, session);
                break;
            case "accesosBloqueados":
                accesosBloqueados(obj, session);
                break;
        }
    }

    public static void getAll(JSONObject obj, SSSessionAbstract session) {
        try {
            String consulta = "select get_asistencias('" + obj.getString("key_empresa") + "') as json";
            String jsonString = SPGConect.ejecutarConsultaString(consulta);
            // Sin asistencias en la empresa get_asistencias devuelve null: es una lista vacía, no un error.
            JSONArray data = jsonString == null ? new JSONArray() : new JSONArray(jsonString);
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

    /** Hora local del ingreso: la que se manda (yyyy-MM-dd[T| ]HH:mm[:ss]) o ahora. */
    static LocalDateTime fecha(String valor) throws Exception {
        if (valor == null || valor.trim().isEmpty() || valor.equals("null")) return LocalDateTime.now().withNano(0);
        String v = valor.trim().replace(' ', 'T');
        if (v.length() == 10) v += "T00:00:00";
        if (v.length() == 16) v += ":00";
        if (v.length() > 19) v = v.substring(0, 19);
        try {
            return LocalDateTime.parse(v, FORMATO);
        } catch (Exception e) {
            throw new Exception("Fecha y hora inválidas: " + valor);
        }
    }

    private static String q(String s) {
        return "'" + s.replace("'", "''") + "'";
    }

    /** Filas de acceso_evaluar de un cliente (una por suscripción vigente, en orden de uso). */
    public static JSONArray evaluar(String key_empresa, String key_cliente, LocalDateTime ahora, boolean conHorario)
            throws Exception {
        String consulta = "select acceso_evaluar(" + q(key_empresa) + ", " + q(ahora.format(FORMATO)) + "::timestamp, "
                + (key_cliente == null ? "null" : q(key_cliente)) + ", " + conHorario + ") as json";
        String s = SPGConect.ejecutarConsultaString(consulta);
        return s == null ? new JSONArray() : new JSONArray(s);
    }

    /**
     * Sucursal del ingreso (§8 G): marca en cada fila si el plan da acceso en key_sucursal (entra_aqui) y sus
     * sucursales_acceso (modelo.key_sucursales_acceso; null = solo la sucursal donde se vendió, sucursal_venta).
     * Sin key_sucursal no marca nada.
     */
    public static void marcarSucursal(JSONArray filas, String key_sucursal) throws Exception {
        if (key_sucursal == null || key_sucursal.isEmpty() || filas.length() == 0) return;
        StringBuilder keys = new StringBuilder();
        for (int i = 0; i < filas.length(); i++) {
            String km = filas.getJSONObject(i).optString("key_modelo", "");
            if (!km.isEmpty()) keys.append(keys.length() > 0 ? "," : "").append(q(km));
        }
        JSONObject acceso = new JSONObject();
        if (keys.length() > 0) {
            String s = SPGConect.ejecutarConsultaString("select json_object_agg(key, key_sucursales_acceso) as json from modelo where key in ("
                    + keys + ") and key_sucursales_acceso is not null");
            if (s != null) acceso = new JSONObject(s);
        }
        for (int i = 0; i < filas.length(); i++) {
            JSONObject f = filas.getJSONObject(i);
            JSONArray ks = acceso.optJSONArray(f.optString("key_modelo", ""));
            boolean entra = false;
            if (ks == null) entra = key_sucursal.equals(f.optString("key_sucursal"));
            else for (int j = 0; j < ks.length(); j++) if (key_sucursal.equals(ks.optString(j))) entra = true;
            f.put("entra_aqui", entra).put("sucursales_acceso", ks == null ? JSONObject.NULL : ks)
                    .put("sucursal_venta", f.optString("key_sucursal"));
        }
    }

    /**
     * Resumen para un cliente: permitido, la suscripción que se usaría, el motivo si no puede entrar y lo que le
     * queda. Si se pide una suscripción y pasa, se usa esa; si no, la primera que pase. Si las filas vienen marcadas
     * con la sucursal (marcarSucursal), entre las que pasan prefiere una que dé acceso ahí; si ninguna lo da, agrega
     * aviso_sucursal (por ahora solo avisa: no rechaza, §8).
     */
    public static JSONObject resumen(JSONArray filas, String key_suscripcion) {
        JSONObject elegida = null, pedida = null, aqui = null;
        for (int i = 0; i < filas.length(); i++) {
            JSONObject f = filas.getJSONObject(i);
            if (key_suscripcion != null && key_suscripcion.equals(f.optString("key_suscripcion"))) pedida = f;
            if (elegida == null && f.optBoolean("permitido")) elegida = f;
            if (aqui == null && f.optBoolean("permitido") && f.optBoolean("entra_aqui")) aqui = f;
        }
        if (aqui != null && elegida != null && !elegida.optBoolean("entra_aqui", true)) elegida = aqui;
        if (pedida != null && pedida.optBoolean("permitido")
                && (pedida.optBoolean("entra_aqui", true) || aqui == null)) elegida = pedida;
        JSONObject r = new JSONObject().put("suscripciones", filas);
        if (elegida != null) {
            r.put("permitido", true).put("key_suscripcion", elegida.getString("key_suscripcion"))
                    .put("plan", elegida.optString("plan")).put("restante", elegida.opt("restante"));
            if (elegida.has("entra_aqui")) {
                r.put("entra_aqui", elegida.getBoolean("entra_aqui"));
                if (!elegida.getBoolean("entra_aqui")) r.put("aviso_sucursal", avisoSucursal(elegida));
            }
            return r;
        }
        r.put("permitido", false);
        if (filas.length() == 0) {
            r.put("regla", "vigencia").put("motivo", "No tiene una suscripción vigente");
        } else {
            JSONObject f = pedida != null ? pedida : filas.getJSONObject(0);
            r.put("regla", f.optString("regla")).put("motivo", f.optString("motivo"))
                    .put("key_suscripcion", f.getString("key_suscripcion")).put("plan", f.optString("plan"))
                    .put("restante", f.opt("restante"));
        }
        return r;
    }

    /** Texto del aviso cuando el plan no da acceso en la sucursal del ingreso. */
    static String avisoSucursal(JSONObject f) {
        return f.isNull("sucursales_acceso") || !f.has("sucursales_acceso")
                ? "Su plan da acceso solo en la sucursal donde se vendió"
                : f.getJSONArray("sucursales_acceso").length() == 0 ? "Su plan no da acceso en ninguna sucursal"
                        : "Su plan no da acceso en esta sucursal";
    }

    /**
     * asistencia/estadoAcceso: key_empresa, key_cliente, fecha opcional (hora local), con_horario (true),
     * key_sucursal opcional (marca entra_aqui y aviso_sucursal).
     */
    public static void estadoAcceso(JSONObject obj, SSSessionAbstract session) {
        try {
            LocalDateTime ahora = fecha(obj.optString("fecha", null));
            JSONArray filas = evaluar(obj.getString("key_empresa"), obj.getString("key_cliente"), ahora,
                    obj.optBoolean("con_horario", true));
            marcarSucursal(filas, obj.optString("key_sucursal", ""));
            obj.put("data", resumen(filas, obj.optString("key_suscripcion", null)).put("fecha", ahora.format(FORMATO)));
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        }
    }

    /** asistencia/accesosBloqueados: clientes de la empresa con suscripción vigente que hoy no pueden entrar (sin horario). */
    public static void accesosBloqueados(JSONObject obj, SSSessionAbstract session) {
        try {
            LocalDateTime ahora = fecha(obj.optString("fecha", null));
            String s = SPGConect.ejecutarConsultaString("select acceso_bloqueados(" + q(obj.getString("key_empresa"))
                    + ", " + q(ahora.format(FORMATO)) + "::timestamp) as json");
            obj.put("data", s == null ? new JSONArray() : new JSONArray(s));
            obj.put("estado", "exito");
        } catch (Exception e) {
            obj.put("estado", "error");
            obj.put("error", e.getMessage());
            e.printStackTrace();
        }
    }

    /**
     * Registra un ingreso. data: key_cliente, key_empresa, key_sucursal, key_suscripcion (opcional: si no pasa las
     * reglas se usa otra vigente que pase), fecha_on (opcional, hora local; por defecto ahora).
     * forzar=true (molinete: la persona ya entró) registra aunque no pase las reglas, contra la suscripción pedida o
     * la primera vigente. Responde data (la asistencia) y acceso (el estado después del ingreso).
     */
    public static void registro(JSONObject obj, SSSessionAbstract session) {
        try {
            JSONObject data = obj.getJSONObject("data");
            String key_empresa = data.optString("key_empresa", obj.optString("key_empresa", ""));
            String key_cliente = data.optString("key_cliente", "");
            LocalDateTime ahora = fecha(data.optString("fecha_on", null));
            boolean forzar = obj.optBoolean("forzar", false);

            if (!key_empresa.isEmpty() && !key_cliente.isEmpty()) {
                String pedida = data.optString("key_suscripcion", "");
                JSONArray filas = evaluar(key_empresa, key_cliente, ahora, true);
                marcarSucursal(filas, data.optString("key_sucursal", ""));
                JSONObject acceso = resumen(filas, pedida.isEmpty() ? null : pedida);
                if (!acceso.getBoolean("permitido") && !forzar) {
                    obj.put("estado", "error");
                    obj.put("error", acceso.getString("motivo"));
                    obj.put("acceso", acceso);
                    return;
                }
                if (acceso.getBoolean("permitido") || pedida.isEmpty()) {
                    if (acceso.has("key_suscripcion")) data.put("key_suscripcion", acceso.getString("key_suscripcion"));
                }
                if (!acceso.getBoolean("permitido")) obj.put("forzado", acceso.getString("motivo"));
                // Sucursal (§8): por ahora solo avisa; el ingreso se registra igual.
                if (acceso.has("aviso_sucursal")) obj.put("aviso_sucursal", acceso.getString("aviso_sucursal"));
            }

            data.put("key", SUtil.uuid());
            data.put("estado", 1);
            data.put("fecha_on", ahora.format(FORMATO));
            data.put("key_usuario", obj.getString("key_usuario"));
            data.put("key_empresa", key_empresa);
            SPGConect.insertArray(COMPONENT, new JSONArray().put(data));
            obj.put("data", data);
            if (!key_empresa.isEmpty() && !key_cliente.isEmpty()) {
                // Estado después de este ingreso (sin horario): el molinete lo usa para sacar a quien ya no puede entrar.
                obj.put("acceso", resumen(evaluar(key_empresa, key_cliente, ahora, false), null));
            }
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
            // fecha_on es la hora del ingreso: no se pisa al editar (antes se ponía "ahora" y anular o corregir una
            // asistencia la movía al día de hoy). Se cambia solo si se manda.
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
}
