# Evolução da entrega assíncrona

## Arquitetura e decisão

O endpoint síncrono `POST /api/v1/events` permanece disponível. O novo `POST /api/v1/events/async` usa o mesmo `EventRequest`, valida o destino e salva uma `Delivery` como `PENDING`, com zero tentativas, antes de responder `202 Accepted`. A resposta contém `deliveryId`, `status`, `attemptCount`, `responseStatus` e `errorMessage`. A consulta existente `GET /api/v1/deliveries/{id}` acompanha `PENDING → PROCESSING → DELIVERED/FAILED`.

O PostgreSQL é a fila persistente. A escolha evita um broker adicional e permite recuperar entregas após reinicialização. `DeliveryService` compartilha a lógica de envio e Retry entre as duas modalidades; `WebhookHttpClient` continua responsável apenas pelo POST HTTP. O worker é agendado com Spring e não mantém transação aberta durante comunicação ou esperas.

## Concorrência e recuperação

`DeliveryQueue.claimNext()` executa uma transação curta com `FOR UPDATE SKIP LOCKED` e muda uma linha elegível para `PROCESSING`, registrando `processing_started_at` e `lease_token`. Dois workers não reservam a mesma linha simultaneamente. Uma linha `PROCESSING` cujo horário ultrapassou `webhook.async.lease-duration` volta a ser elegível. A conclusão usa `WHERE lease_token = ?`; um worker com token antigo não sobrescreve a reserva nova.

O prazo padrão de reserva é **2 minutos**. Ele deve superar o tempo máximo esperado de HTTP e Retry. Se vencer enquanto a chamada externa ainda estiver em curso, dois processos podem enviar o mesmo evento. Mesmo sem esse caso, uma queda após o destinatário processar o POST e antes de gravar o resultado pode causar reenvio. A solução oferece entrega **pelo menos uma vez**, sem garantia de processamento único. O histórico mantém o resultado final e não registra cada tentativa em uma tabela separada.

`schema.sql` atualiza a restrição de status do PostgreSQL para incluir `PENDING`, inclusive em bancos criados antes desta evolução. A inicialização SQL ocorre após a atualização de esquema pelo Hibernate. Não foi introduzido RabbitMQ, Kafka ou outro serviço de infraestrutura.

## Configuração

| Propriedade | Padrão | Função |
| --- | --- | --- |
| `webhook.async.enabled` | `true` | Ativa o agendamento; `false` nos testes |
| `webhook.async.poll-delay-ms` | `1000` | Intervalo entre ciclos do worker |
| `webhook.async.initial-delay-ms` | `1000` | Espera antes do primeiro ciclo |
| `webhook.async.batch-size` | `10` | Máximo de entregas reservadas por ciclo |
| `webhook.async.lease-duration` | `2m` | Prazo para recuperar `PROCESSING` interrompido |

Os filtros de API Key e limite de 1 MB agora incluem `/api/v1/events/async`. A política de URLs, o limite de 64 KB da resposta, os timeouts e o Retry continuam compartilhados.

## Testes executados

`./mvnw test` concluiu **23 testes, sem falhas ou erros**, com PostgreSQL real. Os cinco cenários novos verificam: resposta `202/PENDING` persistida antes de qualquer chamada HTTP; processamento posterior bem-sucedido; recuperação de `500, 500, 200` e esgotamento em três `500`; reserva concorrente de uma única entrega; recuperação de reserva vencida com proteção contra gravação por token antigo; e bloqueio do envio quando um destino é desativado após a aceitação. Os 18 testes anteriores continuam cobrindo o fluxo síncrono, segurança, validações e Retry.

## Demonstração executada

A validação foi realizada com a API nova em `127.0.0.1:8082`, PostgreSQL local e receptor independente em `127.0.0.1:8091`. No roteiro síncrono, as entregas **78** e **79** terminaram como `DELIVERED` em **1** e **3** tentativas; a consulta confirmou o histórico. No roteiro assíncrono, os eventos retornaram `202/PENDING` em **9 ms** (entrega **80**) e **8 ms** (entrega **81**). A consulta posterior encontrou ambas como `DELIVERED`, em **1** e **3** tentativas, respectivamente. Esses tempos são observações dessa execução, não garantias de latência.

## Limitações e arquivos

O worker processa um lote por vez em cada instância, e o produtor precisa consultar o resultado. Não há deduplicação, histórico por tentativa, fila externa nem prazo de entrega garantido. Uma reserva expirada pode gerar duplicidade, conforme descrito acima.

Arquivos alterados ou adicionados nesta evolução: `WebhookServiceApplication`, `Delivery`, `DeliveryStatus`, `DeliveryService`, `DeliveryQueue`, `DeliveryWorker`, `EventController`, `ApiKeyFilter`, `EventBodyLimitFilter`, `application.yaml`, `schema.sql`, `application.properties` de testes, `AsyncDeliveryTests`, testes dos filtros, `demo/demo-async.py`, `README.md`, `docs/arquitetura.md`, `docs/demo-assincrona.md` e este documento. Alterações que já existiam em `DeliveryService` e `docs/demonstracao.md` antes da branch foram preservadas.
