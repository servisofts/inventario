-- Mercadería en tránsito (R4-R6): lote de compra sin stock hasta que se recibe. Base: servisofts.inventario (2.2).
-- Plan: developers/modulos/inventario-transito-plan.md §10.1. Bitácora: 2026-12-02-inventario-contabilidad-mercaderia-transito.
-- Compatible hacia atrás: columnas nuevas nullable; un lote normal (compra de siempre) las deja en NULL.
-- El tipo de cardex nuevo (ingreso_transito / anulacion_ingreso_transito) no necesita cambio: inventario_cardex.tipo es varchar.
BEGIN;

ALTER TABLE producto
    ADD COLUMN cantidad_compra      numeric,  -- lo comprado en la línea de la compra en tránsito
    ADD COLUMN estado_transito      varchar,  -- NULL = lote normal; en_transito | recibido_parcial | recibido
    ADD COLUMN key_almacen_transito varchar,  -- almacén destino elegido en la compra (se propone al recibir)
    ADD COLUMN key_compra_venta     varchar,  -- la compra (el lote en tránsito no tiene cardex donde guardarla)
    ADD COLUMN cantidad_faltante    numeric,  -- lo que no llegó, decidido en la recepción final
    ADD COLUMN decision_faltante    varchar;  -- revalorizar | perdida | no_comprado

ALTER TABLE producto
    ADD CONSTRAINT producto_estado_transito_chk
        CHECK (estado_transito IS NULL OR estado_transito IN ('en_transito', 'recibido_parcial', 'recibido')),
    ADD CONSTRAINT producto_decision_faltante_chk
        CHECK (decision_faltante IS NULL OR decision_faltante IN ('revalorizar', 'perdida', 'no_comprado'));

CREATE INDEX producto_transito_pendiente_idx ON producto (key_empresa)
    WHERE estado_transito IN ('en_transito', 'recibido_parcial');

-- Lotes en tránsito pendientes de una empresa (opcional: de una sucursal, por el almacén destino).
-- recibido = ingresos de tránsito menos sus anulaciones; pendiente = comprado - recibido - faltante decidido.
CREATE OR REPLACE FUNCTION get_stock_transito(p_key_empresa varchar, p_key_sucursal varchar DEFAULT NULL)
RETURNS json
LANGUAGE sql STABLE
AS $function$
    SELECT coalesce(json_agg(t ORDER BY t.fecha_on), '[]'::json)
    FROM (
        SELECT p.key                  AS key_producto,
               p.key_modelo,
               m.descripcion          AS modelo,
               p.key_compra_venta,
               p.key_compra_venta_detalle,
               p.key_almacen_transito AS key_almacen,
               a.key_sucursal,
               p.fecha_on,
               p.precio_compra,
               p.cantidad_compra,
               coalesce(r.recibido, 0)                                                     AS recibido,
               p.cantidad_compra - coalesce(r.recibido, 0) - coalesce(p.cantidad_faltante, 0) AS pendiente,
               p.estado_transito
        FROM producto p
        JOIN modelo m ON m.key = p.key_modelo
        LEFT JOIN almacen a ON a.key = p.key_almacen_transito
        LEFT JOIN LATERAL (
            SELECT sum(ic.cantidad) AS recibido
            FROM inventario_cardex ic
            WHERE ic.key_producto = p.key
              AND ic.estado > 0
              AND ic.tipo IN ('ingreso_transito', 'anulacion_ingreso_transito')
        ) r ON true
        WHERE p.key_empresa = p_key_empresa
          AND p.estado > 0
          AND p.estado_transito IN ('en_transito', 'recibido_parcial')
          AND (p_key_sucursal IS NULL OR a.key_sucursal = p_key_sucursal)
    ) t;
$function$;

COMMIT;

-- Verificación:
-- \d producto
-- SELECT get_stock_transito('f894ea35-5ad1-4b61-a2d0-9294965be169');   -- RUDDY: [] (todavía no hay lotes en tránsito)

-- Reversa:
-- BEGIN;
-- DROP FUNCTION IF EXISTS get_stock_transito(varchar, varchar);
-- DROP INDEX IF EXISTS producto_transito_pendiente_idx;
-- ALTER TABLE producto DROP CONSTRAINT IF EXISTS producto_estado_transito_chk,
--                      DROP CONSTRAINT IF EXISTS producto_decision_faltante_chk;
-- ALTER TABLE producto DROP COLUMN cantidad_compra, DROP COLUMN estado_transito, DROP COLUMN key_almacen_transito,
--                      DROP COLUMN key_compra_venta, DROP COLUMN cantidad_faltante, DROP COLUMN decision_faltante;
-- COMMIT;
