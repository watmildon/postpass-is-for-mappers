(SELECT osm_type, osm_id FROM postpass_line WHERE osm_type = 'W' AND geom && ST_SetSRID(ST_MakeBox2D(ST_MakePoint(8.3950000,49.0050000),ST_MakePoint(8.4150000,49.0150000)),4326) LIMIT 700)
UNION ALL
(SELECT osm_type, osm_id FROM postpass_point WHERE tags ? 'public_transport' AND geom && ST_SetSRID(ST_MakeBox2D(ST_MakePoint(8.3950000,49.0050000),ST_MakePoint(8.4150000,49.0150000)),4326) LIMIT 150)
UNION ALL
(SELECT osm_type, osm_id FROM postpass_point WHERE tags ? 'amenity' AND geom && ST_SetSRID(ST_MakeBox2D(ST_MakePoint(8.3950000,49.0050000),ST_MakePoint(8.4150000,49.0150000)),4326) LIMIT 150)
