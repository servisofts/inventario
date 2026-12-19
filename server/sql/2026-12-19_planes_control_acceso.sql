-- Reglas de acceso por plan (migración HYBRID / Xperto). Ver developers/modulos/planes-control-acceso-plan.md
-- Aditivo: columnas nulas, tablas y funciones nuevas. 0 o NULL = sin límite.

-- 1. Plan (modelo de clase servicio)
ALTER TABLE modelo ADD COLUMN IF NOT EXISTS limite_ingreso integer;       -- A. ingresos totales que cubre el plan
ALTER TABLE modelo ADD COLUMN IF NOT EXISTS ingresos_por_dia integer;     -- B. máximo por día calendario
ALTER TABLE modelo ADD COLUMN IF NOT EXISTS ingresos_por_semana integer;  -- B2. máximo por semana (lunes a domingo)
ALTER TABLE modelo ADD COLUMN IF NOT EXISTS key_horario varchar;          -- C. horario permitido (tabla horario)
ALTER TABLE modelo ADD COLUMN IF NOT EXISTS precio_variable boolean;      -- D. el cajero escribe el precio al vender

-- 2. Suscripción
ALTER TABLE suscripcion ADD COLUMN IF NOT EXISTS ingresos_consumidos_iniciales integer; -- ingresos ya usados antes de S-ERP (migración)
ALTER TABLE suscripcion ADD COLUMN IF NOT EXISTS key_horario varchar;                   -- horario elegido al vender (manda sobre el del plan)

-- 3. Horarios (catálogo por empresa) y sus franjas por día de la semana (dia ISO: 1 = lunes ... 7 = domingo)
CREATE TABLE IF NOT EXISTS horario (
    key varchar PRIMARY KEY,
    key_usuario varchar,
    fecha_on timestamp,
    estado integer,
    key_empresa varchar,
    descripcion varchar,
    tolerancia integer          -- minutos antes de la entrada y después de la salida
);
CREATE INDEX IF NOT EXISTS horario_key_empresa_idx ON horario (key_empresa);

CREATE TABLE IF NOT EXISTS horario_franja (
    key varchar PRIMARY KEY,
    key_usuario varchar,
    fecha_on timestamp,
    estado integer,
    key_horario varchar,
    dia integer,                -- 1 lunes ... 7 domingo
    hora_inicio time,
    hora_fin time
);
CREATE INDEX IF NOT EXISTS horario_franja_key_horario_idx ON horario_franja (key_horario);

-- 4. Índices para contar ingresos
CREATE INDEX IF NOT EXISTS asistencia_key_suscripcion_idx ON asistencia (key_suscripcion);
CREATE INDEX IF NOT EXISTS suscripcion_key_cliente_idx ON suscripcion (key_cliente);

-- 5. Evaluación de acceso. Una fila por suscripción vigente en _ahora (día calendario), en el orden en que se usan:
--    la que vence primero. Reglas en orden: límite total, por día, por semana, horario.
--    Los ingresos se cuentan de asistencia (estado > 0) + ingresos_consumidos_iniciales (solo para el total).
--    _ahora es la hora local (el servidor y asistencia.fecha_on están en hora de Bolivia).
--    _con_horario = false omite el horario (el molinete no lo puede aplicar con la lista de usuarios).
CREATE OR REPLACE FUNCTION public.acceso_evaluar_filas(_key_empresa varchar, _ahora timestamp,
        _key_cliente varchar DEFAULT NULL, _con_horario boolean DEFAULT true)
RETURNS TABLE (
    key_suscripcion varchar, key_cliente varchar, key_sucursal varchar, key_modelo varchar, plan varchar,
    fecha_inicio date, fecha_fin date,
    limite_ingreso integer, usados_total integer, consumidos_iniciales integer,
    ingresos_por_dia integer, usados_hoy integer,
    ingresos_por_semana integer, usados_semana integer,
    key_horario varchar, horario varchar, franjas_hoy varchar,
    permitido boolean, regla varchar, motivo varchar, restante varchar, orden integer)
LANGUAGE sql STABLE AS $f$
WITH subs AS (
    SELECT s.key, s.key_cliente, s.key_sucursal, s.fecha_inicio::date AS ini, s.fecha_fin::date AS fin,
           COALESCE(s.ingresos_consumidos_iniciales, 0) AS iniciales,
           m.key AS key_modelo, m.descripcion AS plan,
           NULLIF(m.limite_ingreso, 0) AS lim_total,
           NULLIF(m.ingresos_por_dia, 0) AS lim_dia,
           NULLIF(m.ingresos_por_semana, 0) AS lim_semana,
           COALESCE(NULLIF(s.key_horario, ''), NULLIF(m.key_horario, '')) AS key_horario
    FROM suscripcion s
    JOIN producto p ON p.key = s.key_producto
    JOIN modelo m ON m.key = p.key_modelo
    WHERE p.key_empresa = _key_empresa
      AND s.estado > 0
      AND (_key_cliente IS NULL OR s.key_cliente = _key_cliente)
      AND s.fecha_inicio::date <= _ahora::date
      AND (s.fecha_fin IS NULL OR s.fecha_fin::date >= _ahora::date)
), uso AS (
    SELECT s.key,
           count(a.key)::int AS total,
           count(a.key) FILTER (WHERE a.fecha_on::date = _ahora::date)::int AS hoy,
           count(a.key) FILTER (WHERE date_trunc('week', a.fecha_on) = date_trunc('week', _ahora))::int AS semana
    FROM subs s
    LEFT JOIN asistencia a ON a.key_suscripcion = s.key AND a.estado > 0
    GROUP BY s.key
), hor AS (
    -- Horario del día: franjas de hoy, si la hora cae en alguna (± tolerancia) y si el horario tiene franjas.
    SELECT s.key, h.descripcion,
           (SELECT string_agg(to_char(f.hora_inicio, 'HH24:MI') || '–' || to_char(f.hora_fin, 'HH24:MI'), ', ' ORDER BY f.hora_inicio)
              FROM horario_franja f
             WHERE f.key_horario = h.key AND f.estado > 0 AND f.dia = extract(isodow FROM _ahora)::int) AS franjas_hoy,
           EXISTS (SELECT 1 FROM horario_franja f WHERE f.key_horario = h.key AND f.estado > 0) AS tiene_franjas,
           EXISTS (
               SELECT 1 FROM horario_franja f,
                      LATERAL (SELECT extract(epoch FROM f.hora_inicio)::int / 60 - COALESCE(h.tolerancia, 0) AS ini,
                                      extract(epoch FROM f.hora_fin)::int / 60 + COALESCE(h.tolerancia, 0) AS fin,
                                      extract(epoch FROM _ahora::time)::int / 60 AS t) x
                WHERE f.key_horario = h.key AND f.estado > 0 AND f.dia = extract(isodow FROM _ahora)::int
                  AND CASE WHEN f.hora_fin >= f.hora_inicio THEN x.t BETWEEN x.ini AND x.fin
                           ELSE x.t >= x.ini OR x.t <= x.fin END  -- franja que cruza la medianoche
           ) AS en_franja
    FROM subs s
    JOIN horario h ON h.key = s.key_horario AND h.estado > 0
), ev AS (
    SELECT s.*, u.total, u.hoy, u.semana, hor.descripcion AS hor_desc, hor.franjas_hoy,
           CASE
               WHEN s.lim_total IS NOT NULL AND s.iniciales + u.total >= s.lim_total THEN 'limite_ingreso'
               WHEN s.lim_dia IS NOT NULL AND u.hoy >= s.lim_dia THEN 'ingresos_por_dia'
               WHEN s.lim_semana IS NOT NULL AND u.semana >= s.lim_semana THEN 'ingresos_por_semana'
               WHEN _con_horario AND hor.key IS NOT NULL AND hor.tiene_franjas AND NOT hor.en_franja THEN 'horario'
           END AS regla
    FROM subs s
    JOIN uso u ON u.key = s.key
    LEFT JOIN hor ON hor.key = s.key
)
SELECT ev.key, ev.key_cliente, ev.key_sucursal, ev.key_modelo, ev.plan, ev.ini, ev.fin,
       ev.lim_total, ev.iniciales + ev.total, ev.iniciales,
       ev.lim_dia, ev.hoy, ev.lim_semana, ev.semana,
       ev.key_horario, ev.hor_desc, ev.franjas_hoy,
       ev.regla IS NULL,
       ev.regla,
       CASE ev.regla
           WHEN 'limite_ingreso' THEN 'Plan agotado: usó ' || (ev.iniciales + ev.total) || ' de ' || ev.lim_total || ' ingresos'
           WHEN 'ingresos_por_dia' THEN CASE WHEN ev.lim_dia = 1 THEN 'Ya ingresó hoy'
                                             ELSE 'Ya usó sus ' || ev.lim_dia || ' ingresos de hoy' END
           WHEN 'ingresos_por_semana' THEN 'Ya usó sus ' || ev.lim_semana || ' ingresos de esta semana (lunes a domingo)'
           WHEN 'horario' THEN CASE WHEN ev.franjas_hoy IS NULL
                                    THEN 'Fuera de horario: su plan no permite ingresar hoy (' || ev.hor_desc || ')'
                                    ELSE 'Fuera de horario: hoy ' || ev.franjas_hoy || ' (' || ev.hor_desc || ')' END
       END,
       NULLIF(concat_ws(' · ',
           CASE WHEN ev.lim_total IS NOT NULL THEN 'le quedan ' || greatest(ev.lim_total - ev.iniciales - ev.total, 0) || ' de ' || ev.lim_total END,
           CASE WHEN ev.lim_dia IS NOT NULL THEN 'hoy ' || greatest(ev.lim_dia - ev.hoy, 0) || ' de ' || ev.lim_dia END,
           CASE WHEN ev.lim_semana IS NOT NULL THEN 'esta semana ' || greatest(ev.lim_semana - ev.semana, 0) || ' de ' || ev.lim_semana END,
           CASE WHEN ev.franjas_hoy IS NOT NULL THEN 'horario de hoy ' || ev.franjas_hoy END), ''),
       (row_number() OVER (PARTITION BY ev.key_cliente ORDER BY ev.fin NULLS LAST, ev.ini, ev.key))::int
FROM ev
ORDER BY ev.key_cliente, ev.fin NULLS LAST, ev.ini, ev.key;
$f$;

-- JSON con las filas de acceso_evaluar_filas (para inventario asistencia/estadoAcceso y el registro).
CREATE OR REPLACE FUNCTION public.acceso_evaluar(_key_empresa varchar, _ahora timestamp,
        _key_cliente varchar DEFAULT NULL, _con_horario boolean DEFAULT true)
RETURNS json LANGUAGE sql STABLE AS $f$
    SELECT COALESCE(json_agg(t ORDER BY t.key_cliente, t.orden), '[]'::json)
    FROM acceso_evaluar_filas(_key_empresa, _ahora, _key_cliente, _con_horario) t;
$f$;

-- Clientes con suscripción vigente que hoy NO pueden entrar (ninguna de sus suscripciones pasa las reglas),
-- sin horario. Lo usa serp para no cargarlos en el molinete.
CREATE OR REPLACE FUNCTION public.acceso_bloqueados(_key_empresa varchar, _ahora timestamp)
RETURNS json LANGUAGE sql STABLE AS $f$
    SELECT COALESCE(json_agg(json_build_object('key_cliente', b.key_cliente, 'motivo', b.motivo)), '[]'::json)
    FROM (
        SELECT t.key_cliente, (array_agg(t.motivo ORDER BY t.orden))[1] AS motivo
        FROM acceso_evaluar_filas(_key_empresa, _ahora, NULL, false) t
        GROUP BY t.key_cliente
        HAVING NOT bool_or(t.permitido)
    ) b;
$f$;

-- Horarios de una empresa con sus franjas.
CREATE OR REPLACE FUNCTION public.get_horarios(_key_empresa varchar)
RETURNS json LANGUAGE sql STABLE AS $f$
    SELECT COALESCE(json_agg(json_build_object(
               'key', h.key, 'descripcion', h.descripcion, 'tolerancia', h.tolerancia, 'estado', h.estado,
               'key_empresa', h.key_empresa, 'fecha_on', h.fecha_on,
               'franjas', COALESCE((SELECT json_agg(json_build_object('key', f.key, 'dia', f.dia,
                                            'hora_inicio', to_char(f.hora_inicio, 'HH24:MI'),
                                            'hora_fin', to_char(f.hora_fin, 'HH24:MI'))
                                            ORDER BY f.dia, f.hora_inicio)
                                     FROM horario_franja f WHERE f.key_horario = h.key AND f.estado > 0), '[]'::json)
           ) ORDER BY h.descripcion), '[]'::json)
    FROM horario h
    WHERE h.key_empresa = _key_empresa AND h.estado > 0;
$f$;
