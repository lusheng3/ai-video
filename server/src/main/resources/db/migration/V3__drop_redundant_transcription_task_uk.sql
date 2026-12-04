SET @transcription_task_uk_exists = (
    SELECT COUNT(1) FROM information_schema.statistics
    WHERE table_schema = DATABASE()
      AND table_name = 'video_transcription'
      AND index_name = 'uk_transcription_task'
);
SET @drop_transcription_task_uk_sql = IF(
    @transcription_task_uk_exists > 0,
    'ALTER TABLE video_transcription DROP INDEX uk_transcription_task',
    'SELECT 1'
);
PREPARE drop_transcription_task_uk_stmt FROM @drop_transcription_task_uk_sql;
EXECUTE drop_transcription_task_uk_stmt;
DEALLOCATE PREPARE drop_transcription_task_uk_stmt;

SET @transcription_task_idx_exists = (
    SELECT COUNT(1) FROM information_schema.statistics
    WHERE table_schema = DATABASE()
      AND table_name = 'video_transcription'
      AND index_name = 'idx_transcription_task'
);
SET @add_transcription_task_idx_sql = IF(
    @transcription_task_idx_exists = 0,
    'ALTER TABLE video_transcription ADD INDEX idx_transcription_task (task_id)',
    'SELECT 1'
);
PREPARE add_transcription_task_idx_stmt FROM @add_transcription_task_idx_sql;
EXECUTE add_transcription_task_idx_stmt;
DEALLOCATE PREPARE add_transcription_task_idx_stmt;
