CREATE INDEX incidents_recent_activity ON incidents (last_alert_at DESC, id DESC);
