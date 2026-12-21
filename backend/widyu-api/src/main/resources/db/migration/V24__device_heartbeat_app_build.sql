-- 폰 앱과 워치 앱의 빌드 번호(#1292). 버전 이름은 배포해도 「1.0.0」 그대로라 어느 빌드의 자료인지 가를 수 없었다.
-- 기존 행과 옛 앱의 하트비트는 NULL이다. NULL 허용이라 이 칸을 모르는 이전 버전으로 되돌려도 INSERT가 그대로 된다.
ALTER TABLE `device_heartbeat`
  ADD COLUMN `phone_app_build` varchar(20) COLLATE utf8mb4_unicode_ci DEFAULT NULL AFTER `phone_app_ver`,
  ADD COLUMN `watch_app_build` varchar(20) COLLATE utf8mb4_unicode_ci DEFAULT NULL AFTER `watch_app_ver`;
