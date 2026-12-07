# BarkFluff.Identity — карта проекта

Потоки и RPC контракты: [[Backend/Identity]] · ключевые метрики: [[Backend/Identity-Metrics]]. Исходники: Backend/BarkFluff.Identity/.

- Program.cs — Settings, PostgreSQL, Redis, gRPC, MassTransit, XAuth и hosted workers.
- Host/IdentityApiService*.cs — публичный IdentityApi; Host/IdentityServerApiService.cs — service-to-service API с Service policy.
- Services/SignInScenarioService*.cs — registration, challenge sign-in, login mode resolution, FastAuth и session issuance.
- Services/PasswordRecoveryScenarioService.cs — challenge password recovery and proof consumption when setting the recovered password.
- Services/OtpVerificationScenarioService.cs — challenge reauthentication, factor setup/removal gates and recovery codes; legacy factor handlers remain MediatR commands.
- Services/AuthenticationChallengeCompletionService.cs — shared CompleteAuthChallenge validation and dispatch by challenge purpose.
- Services/AuthenticationService*.cs — common challenge state, TTL, delivery, Telegram callbacks, account security/binding and notification settings.
- Features/ и Persistence/ — legacy RPC flows, хранилища и доменные модели; Persistence/Migrations/ — schema.
- Security/ — request abuse guard, security options и failure results.
- Infrastructure/TelegramAuthWorker.cs — обработка входов через Telegram; NotificationQueueSender.cs и Consumers/SessionRevokedConsumer.cs — интеграции событий.
- Контракт: Shared/BarkFluff.Proto/identity_api.proto.

Не объединяйте новый challenge API с legacy Auth/OTP RPC: они остаются разными контрактными потоками.
