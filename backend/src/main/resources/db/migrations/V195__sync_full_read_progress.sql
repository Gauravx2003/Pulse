-- V195 the progress of an unfinished full read (Track 1, change jira-future-sprints). Additive only.
-- A full read (a remap after a new mapping version, or a cursor reset) of a large Jira takes many minutes, and
-- one slow page used to throw all of it away: the next run started from the first record again. A connector
-- whose page batches carry a cursor (Jira: the greatest `updated` stored so far, pages oldest first) now has it
-- saved after each stored page of a full read, with the mapping version it was read with. The next full read
-- of the same version resumes from it; any successful run or a cursor reset clears it.
ALTER TABLE sync_state ADD COLUMN full_cursor text;
ALTER TABLE sync_state ADD COLUMN full_cursor_version integer;
