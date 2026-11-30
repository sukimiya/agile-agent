-- autoDream slice: derived index notes, opportunity watermark, and whether the inventory overview
-- was written by the model (authored) or rendered from items. Original messages are not changed.
ALTER TABLE memory_chunks ADD derived_note MEDIUMTEXT NULL;
ALTER TABLE memory_index_progress ADD dreamed_through_sequence BIGINT NOT NULL DEFAULT 0;
ALTER TABLE user_memory_profiles ADD authored TINYINT NOT NULL DEFAULT 0;
