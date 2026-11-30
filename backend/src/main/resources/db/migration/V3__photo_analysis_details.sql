-- До введения Flyway существовали обе схемы: до и после анализа фото.
-- DatabaseMigrationConfig принимает только точные известные структуры.
-- Поэтому наличие объектов здесь допустимо лишь для принятой новой схемы.
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_type t
        JOIN pg_catalog.pg_namespace n ON n.oid = t.typnamespace
        WHERE n.nspname = 'public' AND t.typname = 'photo_improvement'
    ) THEN
        CREATE TYPE public.photo_improvement AS ENUM ('clutter');
    END IF;
END;
$$;

ALTER TABLE public.photo ADD COLUMN IF NOT EXISTS description text;
ALTER TABLE public.photo ADD COLUMN IF NOT EXISTS improvement_type public.photo_improvement;
ALTER TABLE public.photo ADD COLUMN IF NOT EXISTS edit_instruction text;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint
        WHERE conrelid = 'public.photo'::regclass
            AND conname = 'photo_check2'
    ) THEN
        ALTER TABLE public.photo ADD CONSTRAINT photo_check2
            CHECK ((improvement_type IS NULL) = (edit_instruction IS NULL));
    END IF;
END;
$$;
