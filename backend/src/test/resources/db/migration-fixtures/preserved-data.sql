-- Application data must survive adoption of either released schema by Flyway.
BEGIN;
INSERT INTO users (id,login,name,password_hash,role,created_at)
VALUES ('11111111-1111-4111-8111-111111111111','migration.agent','Агент','preserved-hash','admin','2026-11-17T12:00:00Z');
INSERT INTO session (token_hash,user_id,created_at,expires_at)
VALUES (decode('0123456789abcdef','hex'),'11111111-1111-4111-8111-111111111111','2026-11-17T12:00:00Z','2099-11-17T12:00:00Z');
INSERT INTO channel_version (id,channel_id,number,instruction,checklist,title_limit,text_limit,created_at)
SELECT '22222222-2222-4222-8222-222222222222',id,2,
    'Особые условия агента: мебель остаётся, без комиссии.',
    '["Авторский чек-лист"]'::jsonb,73,3210,'2026-11-18T12:00:00Z'
FROM channel WHERE name='ЦИАН';
UPDATE channel SET current_version_id='22222222-2222-4222-8222-222222222222' WHERE name='ЦИАН';
UPDATE channel SET is_active=false WHERE name='Авито';
INSERT INTO channel(id,name,description,current_version_id)
VALUES ('33333333-3333-4333-8333-333333333333','Своя площадка','Не заменять при обновлении','44444444-4444-4444-8444-444444444444');
INSERT INTO channel_version(id,channel_id,number,instruction)
VALUES ('44444444-4444-4444-8444-444444444444','33333333-3333-4333-8333-333333333333',1,'Мой собственный промпт');
INSERT INTO listing(id,user_id,version,status,data,result,created_at,updated_at)
SELECT '55555555-5555-4555-8555-555555555555','11111111-1111-4111-8111-111111111111',7,'ready',
    '{"object":{"type":"flat","area":27},"extra":"Мебель остаётся"}'::jsonb,
    jsonb_build_object('score',83,'channels',jsonb_build_array(jsonb_build_object(
        'channelId',id,'channelVersionId','22222222-2222-4222-8222-222222222222',
        'title','Сохранённый заголовок','text','Сохранённое описание'))),
    '2026-11-17T12:00:00Z','2026-11-18T12:00:00Z'
FROM channel WHERE name='ЦИАН';
INSERT INTO photo(id,listing_id,s3_key,thumbnail_s3_key,file_name,mime_type,size_bytes,status,quality,quality_reason,scene,created_at)
VALUES ('66666666-6666-4666-8666-666666666666','55555555-5555-4555-8555-555555555555',
    'photos/preserved-original.png','photos/preserved-thumbnail.jpg','Кухня.png','image/png',1234,
    'ready','good','Резкий кадр','Кухня','2026-11-17T12:00:00Z');
INSERT INTO file_cleanup(file_key,created_at) VALUES ('photos/already-queued.jpg','2026-11-17T12:00:00Z');
COMMIT;
