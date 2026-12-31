package osu.mps.data

import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.Assume.assumeTrue
import osu.mps.data.migration.DatabaseMigrations
import kotlin.test.Test
import kotlin.test.assertEquals

/** Requires a disposable database: migrations operate on the public schema. */
class StableMigrationPostgresTest {
    @Test
    fun `widen score statistics without losing data and rerun safely`() {
        val url = System.getenv("OSU_MPS_MIGRATION_TEST_JDBC_URL")
        assumeTrue("Set OSU_MPS_MIGRATION_TEST_JDBC_URL to a disposable database", url != null)
        val db = Database.connect(url!!, driver = "org.postgresql.Driver",
            user = System.getenv("OSU_MPS_TEST_DB_USER") ?: "postgres",
            password = System.getenv("OSU_MPS_TEST_DB_PASSWORD") ?: "")
        transaction(db) {
            maxAttempts = 1
            try {
                val occupied = exec("SELECT count(*) FROM pg_tables WHERE schemaname = 'public'") { rs -> rs.next(); rs.getInt(1) }
                check(occupied == 0) { "Migration test requires an empty public schema" }
                exec("CREATE TABLE public.lazer_maximum_statistics (id integer PRIMARY KEY, small_tick_hit smallint, slider_tail_hit smallint)")
                exec("CREATE UNIQUE INDEX lazer_maximum_test_uidx ON public.lazer_maximum_statistics (small_tick_hit, slider_tail_hit) NULLS NOT DISTINCT")
                exec("CREATE TABLE public.lazer_score (id integer PRIMARY KEY, statistics_ignore_miss smallint, statistics_large_tick_miss smallint, statistics_ignore_hit smallint, statistics_good smallint, maximum_statistics_id integer REFERENCES public.lazer_maximum_statistics(id))")
                exec("INSERT INTO public.lazer_maximum_statistics VALUES (1, 123, 456)")
                exec("INSERT INTO public.lazer_score VALUES (1, 123, 456, 789, 3, 1)")
                DatabaseMigrations.run()
                DatabaseMigrations.run()
                exec("INSERT INTO public.lazer_maximum_statistics VALUES (2, 65577, 53914)")
                exec("INSERT INTO public.lazer_score VALUES (2, 43207, 102648, 62231, 42014, 2)")
                assertEquals(2, exec("SELECT count(*) FROM public.lazer_score s JOIN public.lazer_maximum_statistics m ON m.id=s.maximum_statistics_id WHERE (s.id=1 AND s.statistics_good=3 AND s.statistics_ignore_miss=123 AND s.statistics_large_tick_miss=456 AND s.statistics_ignore_hit=789 AND m.small_tick_hit=123 AND m.slider_tail_hit=456) OR (s.id=2 AND s.statistics_good=42014 AND s.statistics_ignore_miss=43207 AND s.statistics_large_tick_miss=102648 AND s.statistics_ignore_hit=62231 AND m.small_tick_hit=65577 AND m.slider_tail_hit=53914)") { rs -> rs.next(); rs.getInt(1) })
                assertEquals(true, exec("SELECT to_regclass('public.lazer_maximum_test_uidx') IS NOT NULL") { rs -> rs.next(); rs.getBoolean(1) })
            } finally {
                rollback()
            }
        }
    }

    @Test
    fun `metadata parsed timestamps start null and survive repeated migrations`() {
        val url = System.getenv("OSU_MPS_MIGRATION_TEST_JDBC_URL")
        assumeTrue("Set OSU_MPS_MIGRATION_TEST_JDBC_URL to a disposable database", url != null)
        val db = Database.connect(url!!, driver = "org.postgresql.Driver",
            user = System.getenv("OSU_MPS_TEST_DB_USER") ?: "postgres",
            password = System.getenv("OSU_MPS_TEST_DB_PASSWORD") ?: "")
        transaction(db) {
            maxAttempts = 1
            try {
                val occupied = exec("SELECT count(*) FROM pg_tables WHERE schemaname = 'public'") { rs -> rs.next(); rs.getInt(1) }
                check(occupied == 0) { "Migration test requires an empty public schema" }
                for (table in listOf("player", "beatmap", "beatmapset")) {
                    exec("CREATE TABLE public.$table (id integer PRIMARY KEY)")
                    exec("INSERT INTO public.$table VALUES (1)")
                }
                DatabaseMigrations.run()
                for (table in listOf("player", "beatmap", "beatmapset")) {
                    assertEquals(true, exec("SELECT last_parsed_at IS NULL FROM public.$table WHERE id = 1") { rs -> rs.next(); rs.getBoolean(1) })
                    exec("UPDATE public.$table SET last_parsed_at = TIMESTAMP '2020-01-01 00:00:00' WHERE id = 1")
                }
                DatabaseMigrations.run()
                for (table in listOf("player", "beatmap", "beatmapset")) {
                    assertEquals(true, exec("SELECT last_parsed_at = TIMESTAMP '2020-01-01 00:00:00' FROM public.$table WHERE id = 1") { rs -> rs.next(); rs.getBoolean(1) })
                }
            } finally {
                rollback()
            }
        }
    }

    @Test
    fun `renames existing stable tables without losing rows or foreign keys and is repeatable`() {
        val url = System.getenv("OSU_MPS_MIGRATION_TEST_JDBC_URL")
        assumeTrue("Set OSU_MPS_MIGRATION_TEST_JDBC_URL to a disposable database", url != null)
        val db = Database.connect(url!!, driver = "org.postgresql.Driver",
            user = System.getenv("OSU_MPS_TEST_DB_USER") ?: "postgres",
            password = System.getenv("OSU_MPS_TEST_DB_PASSWORD") ?: "")
        transaction(db) {
            maxAttempts = 1
            try {
                val occupied = exec("SELECT count(*) FROM pg_tables WHERE schemaname = 'public'") { rs -> rs.next(); rs.getInt(1) }
                check(occupied == 0) { "Migration test requires an empty public schema" }
                DatabaseMigrations.run()
                exec("CREATE TABLE public.match (id integer PRIMARY KEY, name text)")
                exec("CREATE TABLE public.game (id integer PRIMARY KEY, match_id integer REFERENCES public.match(id))")
                exec("CREATE TABLE public.score (id integer PRIMARY KEY, game_id integer REFERENCES public.game(id), mods integer NOT NULL)")
                exec("CREATE TABLE public.event (id integer PRIMARY KEY, match_id integer REFERENCES public.match(id))")
                exec("CREATE TABLE public.match_parser_queue (match_id integer PRIMARY KEY)")
                exec("CREATE TABLE public.match_scan_state (id integer PRIMARY KEY)")
                exec("CREATE TABLE public.match_title_change (id integer PRIMARY KEY)")
                exec("CREATE INDEX match_name ON public.match (name)")
                exec("INSERT INTO public.match VALUES (1, 'test')")
                exec("INSERT INTO public.game VALUES (2, 1)")
                exec("INSERT INTO public.score VALUES (3, 2, 0)")
                DatabaseMigrations.run()
                DatabaseMigrations.run()
                assertEquals(1, exec("SELECT count(*) FROM public.stable_match WHERE id = 1 AND parser_version = 3") { rs -> rs.next(); rs.getInt(1) })
                assertEquals(1, exec("SELECT count(*) FROM public.stable_score s JOIN public.stable_game g ON s.game_id = g.id JOIN public.stable_match m ON g.match_id = m.id") { rs -> rs.next(); rs.getInt(1) })
                assertEquals(2, exec("SELECT count(*) FROM pg_constraint WHERE contype = 'f' AND conrelid IN ('public.stable_game'::regclass, 'public.stable_score'::regclass)") { rs -> rs.next(); rs.getInt(1) })
                assertEquals(true, exec("SELECT to_regclass('public.match') IS NULL AND to_regclass('public.stable_match_name') IS NOT NULL") { rs -> rs.next(); rs.getBoolean(1) })
            } finally {
                rollback()
            }
        }
    }
}
