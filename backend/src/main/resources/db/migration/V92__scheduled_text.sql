-- Null keeps the ordinary worker flow. A fixed report needs no model turn at fire time.
ALTER TABLE work_schedule ADD COLUMN fixed_text text CHECK (length(fixed_text) BETWEEN 1 AND 2000);
