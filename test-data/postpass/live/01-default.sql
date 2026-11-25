SELECT DISTINCT osm_type, osm_id FROM (
-- Objects with a fixme tag in the selected area
SELECT osm_type, osm_id
FROM postpass_pointlinepolygon
WHERE tags ? 'fixme'
  AND geom && ST_SetSRID(ST_MakeBox2D(ST_MakePoint(8.3950000,49.0050000),ST_MakePoint(8.4150000,49.0150000)),4326)
) AS postpass_ids LIMIT 21