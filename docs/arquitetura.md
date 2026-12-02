# Arquitetura e resiliência

## Contexto e componentes

O Webhook Service é um serviço REST independente. Aplicações produtoras enviam um evento JSON e identificam um destino previamente cadastrado. O serviço localiza a URL desse destino, faz um POST síncrono e registra o resultado. O produtor depende apenas do contrato HTTP; o serviço não contém regras específicas de vendas ou agendamentos.

![Componentes do Webhook Service](img/arquitetura.svg)

O Resilience4j Retry é configurado no `DeliveryService` e envolve a chamada ao `WebhookHttpClient`. Os repositórios persistem destinos e entregas no PostgreSQL.

`DestinationController` e `DestinationService` gerenciam nome, URL e ativação. `EventController` recebe eventos e consulta resultados. `DeliveryService` coordena validação do destino, persistência e Retry. `WebhookHttpClient` conhece apenas HTTP. Spring Data JPA acessa o PostgreSQL. SpringDoc gera OpenAPI e Swagger UI; Bean Validation verifica entradas; Lombok reduz código repetitivo nas entidades. Um filtro valida `X-API-Key` nas rotas de negócio; a chave é fornecida por `API_KEY`.

## Sequência de entrega

1. `POST /api/v1/events` valida `destinationId`, `eventType` e `payload`.
2. O destino inexistente gera `404`; o inativo gera `409`, sem chamada externa ou histórico novo.
3. `DeliveryService` persiste a entrega como `PROCESSING`, `attemptCount=0`.
4. O cliente envia o JSON com `Content-Type: application/json`. O contador cresce em cada chamada efetiva.
5. A resposta final, a exceção ou a interrupção define `DELIVERED` ou `FAILED`.
6. O serviço persiste tentativas, último status/corpo HTTP disponível, erro e `completedAt`.
7. A API devolve HTTP `200` com o resultado no corpo. `GET /api/v1/deliveries/{id}` recupera o resultado persistido.

As gravações inicial e final são transações separadas do repositório. Não há transação de banco aberta durante a chamada externa nem durante as esperas do Retry.

## Modalidade assíncrona

`POST /api/v1/events/async` valida o mesmo contrato e salva a entrega como `PENDING` antes de responder HTTP `202`. Um worker agendado reserva linhas elegíveis no PostgreSQL, mudando-as para `PROCESSING` com horário e token de reserva. A seleção usa `FOR UPDATE SKIP LOCKED`, evitando que dois workers assumam a mesma linha ao mesmo tempo. Em seguida, o worker chama o processamento compartilhado do `DeliveryService`, que aplica o Retry já existente e grava o resultado final.

Se o destino for desativado entre a aceitação e o processamento, a entrega termina como `FAILED` sem chamada externa.

A reserva e a atualização final são transações curtas, separadas da chamada HTTP. Se a aplicação cair, linhas `PROCESSING` com reserva vencida podem ser retomadas. A atualização final exige o token da reserva atual, impedindo que uma execução antiga sobrescreva o resultado de outra. Mesmo assim, uma tentativa externa pode ter sido concluída antes da queda ou após o vencimento da reserva; portanto, duplicatas são possíveis. O prazo padrão de dois minutos deve permanecer maior que a duração máxima esperada de uma entrega.

## Política de resiliência

O padrão aplicado é **Retry**, implementado com `resilience4j-retry:2.4.0` por decoração explícita da chamada HTTP. Assim, o Retry atua sobre o envio, sem depender de interceptação AOP ou de chamadas internas entre métodos da mesma classe.

| Resultado | Decisão |
| --- | --- |
| HTTP `2xx` | `DELIVERED`, sem nova tentativa |
| HTTP `408`, `429` ou `5xx` | Repetir até o limite |
| Outros códigos HTTP, inclusive `404` | `FAILED`, sem Retry |
| `IOException`, inclusive timeout e conexão | Repetir até o limite |
| `InterruptedException` | Restaurar interrupção e finalizar `FAILED` |

`application.yaml` define três tentativas totais, esperas de 1 e 2 segundos, timeout de conexão de 5 segundos e timeout por requisição de 10 segundos. `Retry-After` ainda não é interpretado. O processamento é síncrono: o produtor aguarda o resultado final.

## Limites e evolução

O Retry fornece semântica de entrega **pelo menos uma vez**. Se o destinatário processar o evento e perder a resposta, poderá receber o mesmo payload novamente. A API ainda não fornece chave de idempotência ou deduplicação. A autenticação atual usa uma chave compartilhada, sem identidade individual por produtor. Ainda não há fila, processamento assíncrono, migrações versionadas ou histórico individual por tentativa. O esquema é atualizado automaticamente pelo Hibernate apenas nesta configuração inicial; produção deve usar migrações e credenciais próprias.
