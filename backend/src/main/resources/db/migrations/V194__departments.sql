-- Departments become a list the Admin keeps (add, rename, delete) instead of free text, so a manager's Add user
-- form can offer only their own department and everyone spells a department the same way.
--
-- The list starts from the departments user accounts already name (the Users directory's department; a profile's
-- copy follows its account on every save). A department an account names later (a users CSV import, the demo
-- seed) joins the list by itself (trigger below), so a user never points at a department the list does not have.
-- Names are unique ignoring case.
CREATE TABLE departments (
    id         uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    name       text        NOT NULL CHECK (length(btrim(name)) BETWEEN 1 AND 120),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    version    integer     NOT NULL DEFAULT 1
);

CREATE UNIQUE INDEX departments_name_uq ON departments (lower(name));

INSERT INTO departments (name)
SELECT DISTINCT ON (lower(btrim(d))) btrim(d)
FROM (SELECT department AS d FROM users WHERE deleted_at IS NULL) named
WHERE d IS NOT NULL AND btrim(d) <> ''
ORDER BY lower(btrim(d)), btrim(d)
ON CONFLICT DO NOTHING;

CREATE FUNCTION departments_add_named() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.department IS NOT NULL AND btrim(NEW.department) <> '' THEN
        INSERT INTO departments (name) VALUES (btrim(NEW.department)) ON CONFLICT DO NOTHING;
    END IF;

    RETURN NEW;
END $$;

CREATE TRIGGER users_department_listed AFTER INSERT OR UPDATE OF department ON users
    FOR EACH ROW EXECUTE FUNCTION departments_add_named();
