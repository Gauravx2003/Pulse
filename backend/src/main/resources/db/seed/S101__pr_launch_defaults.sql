-- S101 the TFS launch defaults of the PR standard (change tfs-live-connector, task 6.1, design.md decision 8).
-- Hand-written base seed (every environment): S100 is generated and an applied script never changes, so the two
-- moved defaults are written here as the next rule version, the way a Rules save writes one:
--   prMinAppr  2 -> 1                (the TFS branch policy asks for one approval)
--   prTitle    the section 12 pattern -> a Jira key in either KEY type(scope): summary or Product ver | KEY | Area | summary
-- Each moves only while it still holds the default S100 wrote, so a value an Admin saved is kept. Nothing is written
-- when neither does. prDescHeadings and prMinSample are new rules: they read their catalogue default
-- (RuleCatalogue.withDefaults) until saved, as every later rule does, so they are not written here.
DO $$
DECLARE
    old_title constant jsonb := '"^[A-Z]+-\\d+ (feat|fix|refactor|perf|test|docs|chore)(\\([a-z0-9-]+\\))?: \\S.{8,70}[^.]$"'::jsonb;
    new_title constant jsonb := '"^(?=.*\\b[A-Z][A-Z0-9]+-\\d+\\b)(?:[A-Z][A-Z0-9]+-\\d+ (?:feat|fix|refactor|perf|test|docs|chore)(?:\\([^)]+\\))?: .{10,72}|.+\\|.+\\|.+)$"'::jsonb;
    cur_version integer;
    cur_set jsonb;
    next_set jsonb;
    changes jsonb := '{}'::jsonb;
BEGIN
    SELECT version, rule_set INTO cur_version, cur_set FROM rule_versions ORDER BY version DESC LIMIT 1;

    IF cur_version IS NULL THEN
        RETURN;
    END IF;

    next_set := cur_set;

    IF cur_set -> 'prMinAppr' = '2'::jsonb THEN
        next_set := jsonb_set(next_set, '{prMinAppr}', '1'::jsonb);
        changes := changes || jsonb_build_object('prMinAppr', jsonb_build_object('before', 2, 'after', 1));
    END IF;

    IF cur_set -> 'prTitle' = old_title THEN
        next_set := jsonb_set(next_set, '{prTitle}', new_title);
        changes := changes || jsonb_build_object('prTitle', jsonb_build_object('before', old_title, 'after', new_title));
    END IF;

    IF changes = '{}'::jsonb THEN
        RETURN;
    END IF;

    INSERT INTO rule_versions (version, rule_set, diff, reason)
    VALUES (cur_version + 1, next_set, changes, 'TFS launch defaults of the PR standard');

    UPDATE rules SET value = next_set -> key, updated_at = now(), updated_by = NULL, version = version + 1
    WHERE key IN (SELECT jsonb_object_keys(changes));
END $$;
