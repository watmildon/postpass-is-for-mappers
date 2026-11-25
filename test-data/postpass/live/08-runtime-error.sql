SELECT DISTINCT osm_type, osm_id FROM (
SELECT osm_type, osm_id FROM postpass_point WHERE tags ? 'amenity' AND geom && ST_SetSRID(ST_MakeBox2D(ST_MakePoint(8.4030000,49.0085000),ST_MakePoint(8.4055000,49.0100000)),4326) AND (tags->>'amenity')::integer > 0
) AS postpass_ids LIMIT 21