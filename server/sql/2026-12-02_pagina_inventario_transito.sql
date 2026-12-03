-- Página /inventario/almacen/profile/transito (Almacén → Mercadería en tránsito) con permisos ver, recepcionar y anular.
-- Base: servisofts.roles_permisos (2.3, 192.168.5.16). Servicio de páginas 1427e867-... (el mismo de /conta/impuestos).
-- Plan: developers/modulos/inventario-transito-plan.md §10.1. Aplicar junto con la publicación de la app.
-- ver y recepcionar: los roles que hoy ven /inventario/almacen/profile/recepcion_compra (147 roles al 2026-12-02).
-- anular: solo los roles que hoy pueden anular compras (/compra, anular_compra).

BEGIN;

INSERT INTO page (key, descripcion, url, key_servicio, estado, fecha_on)
SELECT gen_random_uuid()::varchar, 'Mercadería en tránsito', '/inventario/almacen/profile/transito',
       '1427e867-c4f7-4602-a1aa-5deabf2d0372', 1, now()
WHERE NOT EXISTS (SELECT 1 FROM page WHERE url = '/inventario/almacen/profile/transito' AND estado > 0);

INSERT INTO permiso (key, key_page, type, descripcion, estado, fecha_on)
SELECT gen_random_uuid()::varchar, p.key, t.type, t.descripcion, 1, now()
FROM page p, (VALUES ('ver', 'Ver mercadería en tránsito'),
                     ('recepcionar', 'Recibir mercadería en tránsito'),
                     ('anular', 'Anular una recepción de mercadería en tránsito')) AS t(type, descripcion)
WHERE p.url = '/inventario/almacen/profile/transito' AND p.estado > 0
  AND NOT EXISTS (SELECT 1 FROM permiso x WHERE x.key_page = p.key AND x.type = t.type AND x.estado > 0);

-- ver y recepcionar
INSERT INTO rol_permiso (key, key_rol, key_permiso, estado, fecha_on)
SELECT gen_random_uuid()::varchar, r.key_rol, p.key, 1, now()
FROM (SELECT DISTINCT rp.key_rol
      FROM rol_permiso rp JOIN permiso pe ON pe.key = rp.key_permiso AND pe.estado > 0
      JOIN page g ON g.key = pe.key_page AND g.estado > 0
      WHERE g.url = '/inventario/almacen/profile/recepcion_compra'
        AND g.key_servicio = '1427e867-c4f7-4602-a1aa-5deabf2d0372'
        AND pe.type = 'ver' AND rp.estado > 0) r,
     permiso p JOIN page g ON g.key = p.key_page
WHERE g.url = '/inventario/almacen/profile/transito' AND g.estado > 0 AND p.estado > 0
  AND p.type IN ('ver', 'recepcionar');

-- anular
INSERT INTO rol_permiso (key, key_rol, key_permiso, estado, fecha_on)
SELECT gen_random_uuid()::varchar, r.key_rol, p.key, 1, now()
FROM (SELECT DISTINCT rp.key_rol
      FROM rol_permiso rp JOIN permiso pe ON pe.key = rp.key_permiso AND pe.estado > 0
      JOIN page g ON g.key = pe.key_page AND g.estado > 0
      WHERE g.url = '/compra' AND pe.type = 'anular_compra' AND rp.estado > 0) r,
     permiso p JOIN page g ON g.key = p.key_page
WHERE g.url = '/inventario/almacen/profile/transito' AND g.estado > 0 AND p.estado > 0
  AND p.type = 'anular';

-- verificar: 3 permisos; ver y recepcionar con los mismos roles
SELECT g.url, p.type, count(rp.key) FROM page g JOIN permiso p ON p.key_page = g.key
LEFT JOIN rol_permiso rp ON rp.key_permiso = p.key AND rp.estado > 0
WHERE g.url = '/inventario/almacen/profile/transito' GROUP BY 1, 2 ORDER BY 2;

COMMIT;

-- Reversa:
-- UPDATE rol_permiso SET estado = 0 WHERE key_permiso IN (SELECT p.key FROM permiso p JOIN page g ON g.key = p.key_page WHERE g.url = '/inventario/almacen/profile/transito');
-- UPDATE permiso SET estado = 0 WHERE key_page IN (SELECT key FROM page WHERE url = '/inventario/almacen/profile/transito');
-- UPDATE page SET estado = 0 WHERE url = '/inventario/almacen/profile/transito';
