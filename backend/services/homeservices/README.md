# `:services:homeservices` — «Дом и быт»

Вертикаль Booking Engine (`:services:booking`): каталог предложений мастеров по категориям работ, расчёт цены на сервере, модерация предложений и визит мастера. Пакет `kz.kunde.homeservices`. Продуктовая картина — [docs/product/home-services.md](../../../docs/product/home-services.md); решения по структуре — [ADR-023](../../../docs/architecture/adr/ADR-023-build-system-and-module-structure.md), CI — [ADR-027](../../../docs/architecture/adr/ADR-027-product-based-selective-ci.md).

## Что внутри

| Контроллер | Маршрут `/api/v1/…` | Кто |
|---|---|---|
| `HomeServicesCatalogController` | `home-services/categories`, `home-services/definitions` | любой |
| `HomeServicesOffersController` | `home-services/offers`, `home-services/offers/{id}/quote` | Consumer (публично) |
| `HomeServicesPartnerOffersController` | `partner/partners/{partnerId}/home-services/offers` (+ `/{id}/transition`) | Partner |
| `HomeServicesPartnerPricingController` | `partner/partners/{partnerId}/home-services/zones`, `offers/{id}/tariff` | Partner |
| `HomeServicesPartnerMastersController` | `partner/partners/{partnerId}/home-services/masters` (+ `/{id}/invite`, `/{id}/deactivate`) | Partner: мастера и коды-приглашения для Executor |
| `HomeServicesAdminOffersController` | `admin/home-services/offers` (+ `/{id}/decision`) | Admin (грант `HOME_SERVICES_CATALOG`) |
| `HomeServicesAdminOrdersController` | `admin/home-services/orders` (+ `/{id}`, `/{id}/masters`, `/{id}/cancel`, `/{id}/reassign`) | Admin (грант `HOME_SERVICES_OPERATIONS`): реестр без контактов клиента, карточка с историей, отмена и переназначение мастера с причиной, версией и аудитом (`home_service_admin_events`, V77); начатую работу (`IN_PROGRESS`) операция не трогает — это спор (H7) |
| `HomeServicesReviewsController` | `home-services/bookings/{id}/review` (POST, GET), `home-services/offers/{id}/reviews`, `home-services/masters/{id}/reviews` | Consumer: отзыв владельца завершённого заказа (один на заказ, повтор идемпотентен), публичные опубликованные отзывы и рассчитанный рейтинг |
| `HomeServicesPartnerReviewsController` | `partner/partners/{partnerId}/home-services/reviews` (+ `/summary`, `/{id}/complaint`) | Partner: отзывы своих площадок, рейтинг организации и мастеров, жалоба на отзыв |
| `HomeServicesExecutorReviewsController` | `executor/home-services/{rating,reviews}` | Executor: свой рейтинг, число выполненных заказов, история отзывов |
| `HomeServicesAdminReviewsController` | `admin/home-services/{reviews,review-complaints}` (+ `/reviews/{id}/moderation`, `/review-complaints/{id}/resolve`) | Admin (грант `HOME_SERVICES_OPERATIONS`): реестр, скрытие/возврат отзыва, разбор жалоб, аудит |
| `HomeServicesVisitController` | `executor/home-services/{link,jobs,jobs/{id}/stage,start,complete}`, `home-services/bookings/{id}/visit` | Executor, Consumer (своя запись) |

Заказ создаётся общим `POST /booking/bookings` (идемпотентно, `Idempotency-Key`); Partner подтверждает через `partner/partners/{id}/booking/bookings/{id}/action`. Порядок визита (`EN_ROUTE → ARRIVED → START → COMPLETE`) принудительно проверяет сервер.

## Флаги

`HOME_SERVICES_ENABLED` (только `local`/`dev`/`test`, иначе приложение не стартует) требует `BOOKING_ENABLED`. Runtime-переключатель — `identity.feature_toggles` (`HOME_SERVICES`). Профиль окружения: `python3 scripts/dev/product_profile.py dev-home-services` — остальные продукты явно выключены.

## Тесты и команды

```bash
cd backend
./gradlew :services:homeservices:test                              # модульные тесты
./gradlew :app:test --tests 'kz.kunde.homeservices.*'              # HTTP + PostgreSQL (нужны DB_URL/DB_USERNAME/DB_PASSWORD)
./gradlew :app:test --tests 'kz.kunde.homeservices.HomeServicesJourneyIntegrationTest'   # сквозной сценарий пяти ролей
```

`HomeServicesJourneyIntegrationTest` — это **API-интеграционный** сценарий (оффер → модерация → заказ → приём → визит → завершение; отмена, доступ, повторы, недопустимые переходы). Он **не заменяет** нативный multi-role E2E на устройствах (в бэклоге Home Services MVP).

Что CI запустит для правки только этого модуля: `git diff --name-only origin/main... | python3 scripts/ci/detect_affected.py --files-from -`.

## Фото заказа (H11, draft)

Маршрут `/api/v1/home-services/bookings/{bookingId}/photos` доступен владельцу заказа.
`POST` принимает исходный JPEG/PNG в теле запроса и UUID в заголовке `Idempotency-Key`.
`GET` возвращает список, `GET /{photoId}` выдаёт подписанный URL на три минуты,
`DELETE /{photoId}` убирает фото из API и ставит объект в очередь очистки.
До начала работ можно приложить до шести фото проблемы. Снимки проходят
декодирование и повторное кодирование. PostgreSQL хранит только метаданные и аудит.

- Executor использует `/api/v1/executor/home-services/jobs/{bookingId}/photos`. Параметр
  `purpose` при загрузке принимает `BEFORE` после прибытия либо `AFTER` и `EXTRA` в ходе работ.
- Partner читает фото своего заказа по `/api/v1/partner/partners/{partnerId}/home-services/orders/{bookingId}/photos`.
- Admin использует `/api/v1/admin/home-services/orders/{bookingId}/photos` с грантом
  `HOME_SERVICES_OPERATIONS`, ограничиваемым продуктом, городом, организацией и заказом.
  Выдача ссылки Admin попадает в аудит.

Фото оффера и отзыва имеют отдельное состояние модерации. Consumer видит опубликованное
фото только пока опубликован родительский оффер или отзыв. Partner управляет галереей своего
оффера, автор управляет фото своего отзыва, а Admin проверяет фото с scoped-грантом.
Маршруты и форматы запросов описаны в OpenAPI.

Для локального теста нужен loopback S3 endpoint с синтетическим пользователем,
который может создавать и удалять тестовые бакеты. При установленной переменной
`HOME_SERVICES_TEST_S3_ENDPOINT` тест использует только
`HOME_SERVICES_TEST_S3_ACCESS_KEY` и `HOME_SERVICES_TEST_S3_SECRET_KEY`.

```bash
cd backend
./gradlew :services:homeservices:test --tests '*HomeServicePhotoStorageIntegrationTest'
./gradlew :app:test --tests '*HomeServicesVisitApiIntegrationTest'
```

Для R2 предусмотрены S3 endpoint, регион `auto` и имя приватного бакета.
Используется S3 API endpoint аккаунта. Публичный доступ к бакету должен быть выключен.
До проверки облачного хранилища флаг `HOME_SERVICES_PHOTOS_ENABLED` остаётся выключенным.
