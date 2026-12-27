-- When the target of a handled report was found to be removed. The retention of the reports of a bundle or a comment
-- that was hidden counts from the day it was shown again or removed (admin specification 9.3.21), and a bundle that is
-- gone leaves no time of its own. Reports of targets that were removed before this are noted the first time the
-- retention runs, which can only keep them longer.
ALTER TABLE social_content_reports ADD COLUMN target_removed_at TIMESTAMPTZ;
