SELECT DISTINCT osm_type, osm_id FROM (
SELECT osm_type, osm_id, tags FROM postpass_point WHERE tags ? 'amenity' AND geom && ST_SetSRID(ST_MakeBox2D(ST_MakePoint(8.4030000,49.0085000),ST_MakePoint(8.4055000,49.0100000)),4326) ORDER BY osm_id DESC LIMIT 3
) AS postpass_ids LIMIT 21