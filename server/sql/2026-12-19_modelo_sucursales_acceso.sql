-- Sucursales donde un plan da ACCESO (molinete, asistencia), aparte de dónde se vende (key_sucursales).
-- modulos/planes-control-acceso-plan.md §8 (G).
-- key_sucursales_acceso: arreglo JSON de key_sucursal.
--   NULL = como siempre: entra solo en la sucursal donde se vendió la suscripción (suscripcion.key_sucursal).
--   [k1, k2] = entra en esas sucursales, sin importar dónde se vendió.
--   [] = no da acceso en ninguna sucursal.
ALTER TABLE modelo ADD COLUMN IF NOT EXISTS key_sucursales_acceso json;
COMMENT ON COLUMN modelo.key_sucursales_acceso IS 'Sucursales donde el plan da acceso (arreglo JSON de key_sucursal). NULL = solo la sucursal de la venta; [] = ninguna.';

-- Planes de la empresa con acceso definido: [{key_modelo, key_sucursales_acceso}]. Lo usa serp (ZKTecoAccesos) para
-- decidir a quién carga en el molinete de cada sucursal. Los planes sin el campo no vienen (regla de siempre).
CREATE OR REPLACE FUNCTION acceso_sucursales_planes(_key_empresa varchar)
RETURNS json LANGUAGE sql STABLE AS $$
    SELECT COALESCE(json_agg(json_build_object('key_modelo', m.key, 'key_sucursales_acceso', m.key_sucursales_acceso)), '[]'::json)
      FROM modelo m
      JOIN marca ma ON ma.key = m.key_marca
     WHERE ma.key_empresa = _key_empresa
       AND m.key_sucursales_acceso IS NOT NULL;
$$;
