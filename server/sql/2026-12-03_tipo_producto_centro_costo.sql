-- Centro de costo por tipo de producto (issue S-ERP/developers#1).
-- Base: servisofts.inventario. Columna nullable, sin default: compatible hacia atrás.
-- Guarda la key de contabilidad.centro_costo (otra base, sin FK). Ventas, compras y pérdidas la mandan
-- en tags.key_centro_costo y contabilidad guarda el reparto 100 % a ese centro.
--
-- REVERSA: ALTER TABLE tipo_producto DROP COLUMN IF EXISTS key_centro_costo;

ALTER TABLE tipo_producto ADD COLUMN IF NOT EXISTS key_centro_costo character varying;
