-- Plan (o producto) disponible solo en ciertas sucursales (modulos/planes-control-acceso-plan.md §7, F).
-- key_sucursales: arreglo JSON de key_sucursal (de empresa.sucursal) donde se vende el modelo.
--   NULL  = se vende en todas las sucursales (lo de siempre).
--   []    = no se vende en ninguna caja.
-- Lo guardan el registro/editar genéricos de modelo (columna json). Lo aplican la caja de la app (punto de venta) y el
-- MCP (venta_registrar); el servidor de ventas no lo valida.
ALTER TABLE modelo ADD COLUMN IF NOT EXISTS key_sucursales json;
COMMENT ON COLUMN modelo.key_sucursales IS 'Sucursales donde se vende (arreglo JSON de key_sucursal). NULL = todas; [] = ninguna.';
