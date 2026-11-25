SELECT DISTINCT osm_type, osm_id FROM (
WITH named AS MATERIALIZED (
  SELECT osm_type, osm_id, tags FROM postpass_pointlinepolygon WHERE geom && ST_SetSRID(ST_MakeBox2D(ST_MakePoint(8.4030000,49.0085000),ST_MakePoint(8.4055000,49.0100000)),4326) AND tags ? 'name'
)
SELECT osm_type, osm_id, tags->>'name' AS name FROM named
) AS postpass_ids LIMIT 21