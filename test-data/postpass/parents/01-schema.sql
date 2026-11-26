SELECT 'column' AS kind, table_name AS a, column_name || ' ' || data_type AS b FROM information_schema.columns WHERE table_schema = 'public' AND table_name IN ('planet_osm_rels', 'planet_osm_ways')
UNION ALL SELECT 'index', tablename, indexdef FROM pg_indexes WHERE schemaname = 'public' AND tablename IN ('planet_osm_rels', 'planet_osm_ways')
UNION ALL SELECT 'function', p.proname, pg_get_function_arguments(p.oid) || ' -> ' || pg_get_function_result(p.oid) FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace WHERE n.nspname = 'public' AND p.proname LIKE 'planet_osm%'
