-- Move the screen output from large objects to a text column. See session-db's
-- V18__Convert_oid_columns_to_text.sql for the reasons and the details.
--
-- The large objects are left in place and become orphans. Remove them afterwards with vacuumlo.

-- the bytes without NUL bytes. bytea has no replace(), so this is done in the escape format,
-- where a NUL is \000 and a backslash is \\. The first alternative keeps the backslashes, so
-- that the text \000 (a backslash and three zeros) isn't taken for a NUL
create function pg_temp.remove_nul(b bytea) returns bytea language sql immutable as $$
  select case when position('\x00'::bytea in b) > 0
    then decode(regexp_replace(encode(b, 'escape'), '(\\\\)|\\000', '\1', 'g'), 'escape')
    else b
  end
$$;

-- text of a large object without NUL characters, or null if the column is null or the large
-- object doesn't exist
create function pg_temp.lo_text(o oid) returns text language sql stable as $$
  select convert_from(pg_temp.remove_nul(lo_get(o)), 'UTF8')
  where exists (select 1 from pg_largeobject_metadata where oid = o)
$$;

alter table jobhistory alter column screenoutput type text using pg_temp.lo_text(screenoutput);
