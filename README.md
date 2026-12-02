# Webhook Service

**Trabalho Prático 2 de Reuso de Software**

Serviço Spring Boot em Java 25 para entrega reutilizável de webhooks. A API cadastra destinos e envia eventos por HTTP POST de forma síncrona ou assíncrona, com até três tentativas para falhas temporárias.

## Funcionalidades e tecnologias

- Cadastro, consulta, atualização e desativação de destinos HTTP/HTTPS.
- Recebimento de eventos JSON, entrega com Retry e consulta do resultado persistido.
- Entrega assíncrona com fila persistida no PostgreSQL e consulta posterior pelo `deliveryId`.
- Proteção das rotas de negócio por API Key, validação de URLs e limites de tamanho.

O projeto usa Java 25, Spring Boot 4, Maven, PostgreSQL 17, Spring Data JPA, Resilience4j Retry, SpringDoc OpenAPI e Docker Compose. O fluxo principal é `filtros → controllers → serviços → PostgreSQL e cliente HTTP`. O `DeliveryService` coordena tentativas e persistência; o `WebhookHttpClient` apenas envia o POST externo.

## Instalação e execução local

Requisitos: JDK 25 e Docker com Compose. Importe `pom.xml` na IDE como projeto Maven e selecione o JDK 25. Na raiz deste repositório:

```sh
export API_KEY='substitua-por-uma-chave-secreta'
docker compose up -d --wait
./mvnw test
./mvnw spring-boot:run
```

O PostgreSQL fica disponível em `localhost:5433`; a aplicação escuta na porta `8080`. Para parar o banco, execute `docker compose down` (preserva os dados do volume). O comando `./mvnw package` gera o JAR em `target/`. Os testes usam o PostgreSQL real e exigem que ele esteja ativo.

## Execução completa no Docker

Com Docker e Compose, sem instalar JDK localmente, defina `API_KEY` no ambiente e execute `docker compose --profile full up -d --build --wait`. O perfil `full` compila e inicia a aplicação após o PostgreSQL ficar saudável. Acesse a API em `http://localhost:8080`. Use `docker compose --profile full logs -f app` para acompanhar a inicialização e `docker compose --profile full down` para parar os serviços. O volume do banco é preservado; `down -v` também remove os dados.

O perfil padrão (`docker compose up -d --wait`) inicia somente o banco, para desenvolvimento com Maven ou IDE. Não execute simultaneamente a aplicação local e o perfil `full` na mesma porta `8080`.

## Configuração

| Variável | Padrão local | Uso |
| --- | --- | --- |
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://localhost:5433/webhook_service` | Conexão JDBC |
| `SPRING_DATASOURCE_USERNAME` | `webhook` | Usuário do banco |
| `SPRING_DATASOURCE_PASSWORD` | `webhook` | Senha do banco |
| `API_KEY` | sem padrão | Chave exigida em `X-API-Key` para rotas de negócio |
| `WEBHOOK_ALLOW_PRIVATE_DESTINATIONS` | `false` | Permite destinos locais ou privados apenas em testes e demonstrações confiáveis |

`application.yaml` define três tentativas de entrega, esperas de 1 e 2 segundos, timeout de conexão de 5 segundos e timeout por requisição de 10 segundos. O corpo de `POST /api/v1/events` tem limite de 1 MB; a resposta do destino, 64 KB. O Compose configura a URL JDBC interna para `postgres:5432` quando a aplicação roda no container.

O worker assíncrono consulta o banco a cada segundo (`webhook.async.poll-delay-ms`), processa até dez entregas por ciclo (`batch-size`) e recupera reservas com mais de dois minutos (`lease-duration`). `webhook.async.enabled` permite desativar o agendamento, especialmente em testes. Ajuste o prazo da reserva para superar o tempo máximo de envio e Retry configurado.

A documentação OpenAPI fica em `http://localhost:8080/v3/api-docs` e a interface Swagger em `http://localhost:8080/swagger-ui/index.html`.

As credenciais locais padrão são `webhook`/`webhook`, para desenvolvimento. Substitua-as em outros ambientes. Não use essas credenciais de exemplo em produção.

`DestinationRepositoryTests` grava e lê uma entidade `Destination` no PostgreSQL real. Os testes exigem que o container esteja ativo. O esquema é criado ou atualizado automaticamente por Hibernate (`ddl-auto: update`) nesta etapa inicial; migrações versionadas devem substituir essa opção antes de produção.

## API atual

- `POST /api/v1/destinations` cria um destino com `name` e `url`.
- `GET /api/v1/destinations` lista destinos; `GET /api/v1/destinations/{id}` consulta um.
- `PUT /api/v1/destinations/{id}` atualiza nome e URL.
- `PATCH /api/v1/destinations/{id}/status` recebe `{"active":false}` para desativar ou `true` para reativar.
- `POST /api/v1/events` recebe `destinationId`, `eventType` e `payload` JSON; devolve `deliveryId`, `status`, `attemptCount`, `responseStatus` e `errorMessage`.
- `POST /api/v1/events/async` recebe o mesmo JSON; persiste a entrega e devolve HTTP `202` com `deliveryId`, `status: PENDING` e `attemptCount: 0`.
- `GET /api/v1/deliveries/{id}` consulta o resultado persistido da entrega.

Exemplo de evento: `{"destinationId":1,"eventType":"order.created","payload":{"orderId":7}}`. Apenas destinos ativos recebem eventos. Uma resposta HTTP 2xx do destinatário marca a entrega como `DELIVERED`. HTTP 408, 429, 5xx e falhas de comunicação são repetidos até três tentativas, com esperas de 1 e 2 segundos. Outros erros HTTP terminam como `FAILED` sem repetição. A resposta da API é HTTP 200 com o resultado da entrega no corpo. As rotas de negócio exigem o cabeçalho `X-API-Key`; chave ausente ou inválida retorna `401`. Swagger e `/v3/api-docs` permanecem públicos. Ainda não há deduplicação de eventos.

No modo assíncrono, consulte `GET /api/v1/deliveries/{deliveryId}` até obter `DELIVERED` ou `FAILED`. A reserva atômica usa `FOR UPDATE SKIP LOCKED`; o envio HTTP ocorre fora da transação. Se o processo cair, uma entrega em `PROCESSING` volta a ser elegível após o prazo da reserva. Isso pode causar novo envio ao destinatário: a semântica é **pelo menos uma vez**, sem deduplicação.

Requisições inválidas retornam `400`, recursos ausentes retornam `404` e destinos inativos retornam `409`. O corpo de erro contém `field`, `message`, `statusCode` e `error`. A entrega é gravada antes do envio com `PROCESSING` e zero tentativas; ao final, são persistidos status, tentativas realizadas, última resposta disponível, erro e horário de conclusão. O Retry envolve apenas a comunicação HTTP; as gravações no banco ocorrem fora dessa espera.

## Exemplo de uso

Com a aplicação iniciada para a demonstração local e `python3 demo/receiver.py` em execução, cadastre um destino. Substitua o ID no segundo comando pelo valor retornado no cadastro:

```sh
curl -sS -X POST http://localhost:8080/api/v1/destinations \
  -H "X-API-Key: $API_KEY" -H 'Content-Type: application/json' \
  -d '{"name":"Teste local","url":"http://127.0.0.1:8090/webhook"}'

curl -sS -X POST http://localhost:8080/api/v1/events \
  -H "X-API-Key: $API_KEY" -H 'Content-Type: application/json' \
  -d '{"destinationId":1,"eventType":"pedido_criado","payload":{"orderId":1523}}'
```

Uma entrega bem-sucedida retorna, por exemplo, `{"deliveryId":42,"status":"DELIVERED","attemptCount":1,"responseStatus":200,"errorMessage":null}`. Os IDs variam conforme o banco. Consulte o resultado em `GET /api/v1/deliveries/{deliveryId}`. A API pode responder HTTP `200` mesmo quando o status da entrega for `FAILED`; verifique o corpo.

## Testes, estrutura e limites

Execute `docker compose up -d --wait` e `./mvnw test`. Os testes JUnit usam PostgreSQL real e um destinatário HTTP local. `src/main/java/.../destination/` contém cadastro e política de URLs; `delivery/`, envio, Retry e histórico; `config/`, filtros e OpenAPI; `src/test/java/` espelha esses módulos. Os diagramas e o relatório ficam em `docs/`; a demonstração fica em `demo/`.

A versão atual usa uma chave compartilhada e pode reenviar eventos após falhas temporárias ou recuperação de uma reserva expirada. Não oferece deduplicação nem histórico individual por tentativa. O bloqueio de destinos privados reduz o risco de SSRF, mas não elimina uma troca de resposta DNS entre validação e conexão.

## Demonstração e documentos

Para a demonstração local, inicie a aplicação com `WEBHOOK_ALLOW_PRIVATE_DESTINATIONS=true ./mvnw spring-boot:run`. Em seguida, abra um terminal para `python3 demo/receiver.py` e outro para `bash demo/demo.sh` com `API_KEY` definida. O primeiro evento representa vendas e tem sucesso imediato; o segundo representa agendamentos e recebe duas respostas `500` antes do sucesso. Um script simula os dois contextos sem mudanças no serviço. Detalhes estão em [arquitetura](docs/arquitetura.md), [roteiro de demonstração](docs/demonstracao.md), [relatório técnico em DOCX](docs/relatorio-tecnico.docx), [fonte Markdown do relatório](docs/relatorio-tecnico.md) e [apresentação](docs/apresentacao.md).

Os arquivos Markdown são as fontes editáveis do relatório e da apresentação.

Para demonstrar o modo assíncrono com o mesmo destinatário, execute `python3 demo/demo-async.py` após iniciar a API e o receptor. O script mostra o retorno `202/PENDING`, consulta o estado até a conclusão e verifica uma entrega imediata e outra recuperada após `500, 500, 200`. Consulte [evolução assíncrona](docs/evolucao-assincrona.md) e [roteiro assíncrono](docs/demo-assincrona.md).
