package osu.mps.data.migration

import org.jetbrains.exposed.sql.transactions.TransactionManager

object DatabaseMigrations {

    // Each migration must be safe to run again when the application starts.
    fun run() {
        renameStableTables()
        addMatchParserVersion()
        allowUnknownScoreDetails()
        addBeatmapLazerOnly()
        addBeatmapsetAndPlayerFields()
        addMetadataParsedAt()
        allowUnplayedLazerPlaylistItems()
        widenLazerStatistics()
    }

    private fun widenLazerStatistics() {
        TransactionManager.current().exec(
            """
            DO $$
            DECLARE changes text;
            BEGIN
                SELECT string_agg(format('ALTER COLUMN %I TYPE INTEGER', attname), ', ' ORDER BY attname)
                INTO changes
                FROM pg_attribute
                WHERE attrelid = to_regclass('public.lazer_score')
                  AND attname IN ('statistics_ignore_miss', 'statistics_large_tick_miss', 'statistics_ignore_hit', 'statistics_good')
                  AND atttypid = 'smallint'::regtype AND NOT attisdropped;
                IF changes IS NOT NULL THEN
                    EXECUTE 'ALTER TABLE public.lazer_score ' || changes;
                END IF;
                SELECT string_agg(format('ALTER COLUMN %I TYPE INTEGER', attname), ', ' ORDER BY attname)
                INTO changes
                FROM pg_attribute
                WHERE attrelid = to_regclass('public.lazer_maximum_statistics')
                  AND attname IN ('small_tick_hit', 'slider_tail_hit')
                  AND atttypid = 'smallint'::regtype AND NOT attisdropped;
                IF changes IS NOT NULL THEN
                    EXECUTE 'ALTER TABLE public.lazer_maximum_statistics ' || changes;
                END IF;
            END $$;
            """.trimIndent()
        )
    }

    private fun addMetadataParsedAt() {
        TransactionManager.current().exec(
            """
            DO $$ BEGIN
                IF to_regclass('public.player') IS NOT NULL THEN
                    ALTER TABLE public.player ADD COLUMN IF NOT EXISTS last_parsed_at TIMESTAMP;
                END IF;
                IF to_regclass('public.beatmap') IS NOT NULL THEN
                    ALTER TABLE public.beatmap ADD COLUMN IF NOT EXISTS last_parsed_at TIMESTAMP;
                END IF;
                IF to_regclass('public.beatmapset') IS NOT NULL THEN
                    ALTER TABLE public.beatmapset ADD COLUMN IF NOT EXISTS last_parsed_at TIMESTAMP;
                END IF;
            END $$;
            """.trimIndent()
        )
    }

    private fun renameStableTables() {
        TransactionManager.current().exec(
            """
            DO $$
            DECLARE
                old_name text;
                new_name text;
            BEGIN
                FOREACH old_name IN ARRAY ARRAY[
                    'match', 'event', 'game', 'score', 'match_parser_queue', 'match_scan_state', 'match_title_change'
                ] LOOP
                    new_name := 'stable_' || old_name;
                    IF to_regclass('public.' || old_name) IS NOT NULL THEN
                        IF to_regclass('public.' || new_name) IS NOT NULL THEN
                            RAISE EXCEPTION 'Cannot rename %: public.% already exists', old_name, new_name;
                        END IF;
                        EXECUTE format('ALTER TABLE public.%I RENAME TO %I', old_name, new_name);
                    END IF;
                END LOOP;

                FOREACH old_name IN ARRAY ARRAY[
                    'match_name', 'event_user_id', 'game_beatmap_id', 'score_user_id', 'match_title_change_match_id'
                ] LOOP
                    new_name := 'stable_' || old_name;
                    IF to_regclass('public.' || old_name) IS NOT NULL THEN
                        IF to_regclass('public.' || new_name) IS NOT NULL THEN
                            RAISE EXCEPTION 'Cannot rename index %: public.% already exists', old_name, new_name;
                        END IF;
                        EXECUTE format('ALTER INDEX public.%I RENAME TO %I', old_name, new_name);
                    END IF;
                END LOOP;
            END $$;
            """.trimIndent()
        )
    }

    private fun allowUnplayedLazerPlaylistItems() {
        TransactionManager.current().exec(
            """
            DO $$ BEGIN
                IF EXISTS (
                    SELECT 1 FROM pg_attribute WHERE attrelid = to_regclass('public.lazer_playlist_item')
                    AND attname = 'room_type' AND NOT attisdropped AND attnotnull
                ) THEN
                    ALTER TABLE public.lazer_playlist_item ALTER COLUMN room_type DROP NOT NULL;
                END IF;
            END $$;
            """.trimIndent()
        )
    }

    private fun addBeatmapsetAndPlayerFields() {
        TransactionManager.current().exec(
            """
            DO $$ BEGIN
                IF to_regclass('public.beatmapset') IS NOT NULL THEN
                    ALTER TABLE public.beatmapset ADD COLUMN IF NOT EXISTS anime_cover BOOLEAN;
                    ALTER TABLE public.beatmapset ADD COLUMN IF NOT EXISTS source TEXT;
                    ALTER TABLE public.beatmapset ADD COLUMN IF NOT EXISTS spotlight BOOLEAN;
                    ALTER TABLE public.beatmapset ADD COLUMN IF NOT EXISTS nsfw BOOLEAN;
                    ALTER TABLE public.beatmapset ADD COLUMN IF NOT EXISTS status TEXT;
                    ALTER TABLE public.beatmapset ADD COLUMN IF NOT EXISTS track_id INTEGER;
                    ALTER TABLE public.beatmapset ADD COLUMN IF NOT EXISTS video BOOLEAN;
                END IF;
                IF to_regclass('public.player') IS NOT NULL THEN
                    ALTER TABLE public.player ADD COLUMN IF NOT EXISTS default_group TEXT;
                    ALTER TABLE public.player ADD COLUMN IF NOT EXISTS profile_colour TEXT;
                    ALTER TABLE public.player ADD COLUMN IF NOT EXISTS profile_hue INTEGER;
                END IF;
            END $$;
            """.trimIndent()
        )
    }

    private fun addBeatmapLazerOnly() {
        TransactionManager.current().exec(
            """
            DO $$ BEGIN
                IF to_regclass('public.beatmap') IS NOT NULL THEN
                    IF NOT EXISTS (
                        SELECT 1 FROM pg_attribute WHERE attrelid = 'public.beatmap'::regclass
                          AND attname = 'lazer_only' AND NOT attisdropped
                    ) THEN
                        ALTER TABLE public.beatmap ADD COLUMN lazer_only BOOLEAN NOT NULL DEFAULT FALSE;
                        ALTER TABLE public.beatmap ALTER COLUMN lazer_only DROP DEFAULT;
                    ELSIF EXISTS (
                        SELECT 1 FROM pg_attribute WHERE attrelid = 'public.beatmap'::regclass
                          AND attname = 'lazer_only' AND NOT attisdropped AND NOT attnotnull
                    ) THEN
                        UPDATE public.beatmap SET lazer_only = FALSE WHERE lazer_only IS NULL;
                        ALTER TABLE public.beatmap ALTER COLUMN lazer_only SET NOT NULL;
                    END IF;
                END IF;
            END $$;
            """.trimIndent()
        )
    }

    private fun addMatchParserVersion() {
        TransactionManager.current().exec(
            """
            DO $$ BEGIN
                IF to_regclass('public.stable_match') IS NOT NULL THEN
                    IF NOT EXISTS (
                        SELECT 1 FROM pg_attribute
                        WHERE attrelid = 'public.stable_match'::regclass
                          AND attname = 'parser_version' AND NOT attisdropped
                    ) THEN
                        ALTER TABLE public.stable_match ADD COLUMN parser_version SMALLINT NOT NULL DEFAULT 3;
                        ALTER TABLE public.stable_match ALTER COLUMN parser_version DROP DEFAULT;
                    ELSIF EXISTS (
                        SELECT 1 FROM pg_attribute
                        WHERE attrelid = 'public.stable_match'::regclass
                          AND attname = 'parser_version' AND NOT attisdropped AND NOT attnotnull
                    ) THEN
                        UPDATE public.stable_match SET parser_version = 3 WHERE parser_version IS NULL;
                        ALTER TABLE public.stable_match ALTER COLUMN parser_version SET NOT NULL;
                    END IF;
                END IF;
            END $$;
            """.trimIndent()
        )
    }

    private fun allowUnknownScoreDetails() {
        TransactionManager.current().exec(
            """
            DO $$
            DECLARE
                column_name text;
            BEGIN
                IF to_regclass('public.stable_score') IS NOT NULL THEN
                    FOREACH column_name IN ARRAY ARRAY['mods', 'match_slot', 'match_team', 'match_pass'] LOOP
                        IF EXISTS (
                            SELECT 1 FROM pg_attribute
                            WHERE attrelid = 'public.stable_score'::regclass
                              AND attname = column_name AND NOT attisdropped AND attnotnull
                        ) THEN
                            EXECUTE format('ALTER TABLE public.stable_score ALTER COLUMN %I DROP NOT NULL', column_name);
                        END IF;
                    END LOOP;
                END IF;
            END $$;
            """.trimIndent()
        )
    }
}
