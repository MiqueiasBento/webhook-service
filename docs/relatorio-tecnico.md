# Webhook Service

Serviço reutilizável de entrega de eventos

## 1. Introdução
Este trabalho adota a abordagem de serviço reutilizável. O artefato é uma API REST independente que recebe eventos JSON de aplicações produtoras e os encaminha por HTTP a sistemas destinatários previamente cadastrados. A funcionalidade é genérica: não contém entidades de vendas, agendamentos ou outros domínios. Cada produtor informa um destino, um tipo de evento e um payload. Dessa forma, consumidores de contextos diferentes reutilizam o mesmo cadastro, envio, tratamento de falhas e consulta de resultados.

O problema tratado é a repetição da lógica de integração. Sem um serviço comum, cada aplicação precisa implementar envio HTTP, armazenamento de destinos, controle de timeout, novas tentativas e histórico. Além do custo de implementação, políticas diferentes entre produtores dificultam manutenção e observação. A solução centraliza essas responsabilidades em um contrato HTTP documentado por OpenAPI.

O objetivo é demonstrar reuso por serviço e um padrão de resiliência, como exigido no enunciado. O padrão escolhido é Retry. O trabalho também entrega código-fonte, instruções de execução, configuração em Docker Compose, testes automatizados e uma demonstração de dois contextos consumidores. O escopo atual é síncrono: a resposta ao produtor é enviada somente após a entrega ou esgotamento das tentativas. Não há mensageria nem processamento em segundo plano.

![Figura 1 — Contexto de reuso do serviço](img/contexto.svg)

*Figura 1. Vendas e agendamentos representam dois contextos de uso da mesma API. No repositório, um script simula os dois produtores; não existem duas aplicações produtoras independentes.*

## 2. Descrição da solução
O Webhook Service oferece operações para cadastrar, consultar, atualizar e desativar destinos. Um destino tem identificador numérico, nome, URL HTTP/HTTPS, estado ativo e datas de criação e atualização. A desativação impede novos envios sem excluir os registros anteriores. O produtor chama `POST /api/v1/events` com `destinationId`, `eventType` e `payload`. O serviço verifica que o destino existe e está ativo antes de persistir a entrega inicial.

A entrega possui destino associado, tipo, payload, status, contador de tentativas, último status e corpo HTTP, erro e horários. O registro é criado como `PROCESSING` com zero tentativas. Depois do envio, é atualizado para `DELIVERED` quando o destinatário responde com código 2xx, ou `FAILED` em falhas definitivas e após esgotar o Retry. A rota `GET /api/v1/deliveries/{id}` permite consultar o resultado persistido.

A API separa o processamento da solicitação do resultado externo. Assim, `POST /api/v1/events` responde com HTTP 200 quando a solicitação foi processada, mesmo se o destinatário terminou em `FAILED`; o corpo informa `deliveryId`, `status`, `attemptCount`, `responseStatus` e `errorMessage`. Dados inválidos retornam 400, destino ou entrega ausente retorna 404 e destino inativo retorna 409. Essa convenção deve ser considerada pelo produtor: ele precisa inspecionar `status`, não somente o código HTTP da API.

### 2.1. Contrato HTTP

| Método e rota | Finalidade | Resultado principal |
| --- | --- | --- |
| `POST /api/v1/destinations` | Cadastrar nome e URL | `201 Created` com destino e cabeçalho `Location` |
| `GET /api/v1/destinations` e `GET /api/v1/destinations/{id}` | Listar e consultar | `200 OK`; ID ausente: `404` |
| `PUT /api/v1/destinations/{id}` | Atualizar nome e URL | `200 OK` |
| `PATCH /api/v1/destinations/{id}/status` | Ativar ou desativar com `{"active":false}` | `200 OK` |
| `POST /api/v1/events` | Processar e encaminhar evento | `200 OK` com resultado da entrega |
| `GET /api/v1/deliveries/{id}` | Recuperar resultado persistido | `200 OK`; ID ausente: `404` |

Exemplo de evento aceito, com identificador numérico de destino e payload específico do produtor:

```http
POST /api/v1/events HTTP/1.1
Content-Type: application/json
X-API-Key: <chave-configurada>

{"destinationId":1,"eventType":"pedido_criado","payload":{"orderId":1523}}
```

Exemplo ilustrativo de resposta após uma entrega bem-sucedida; o ID e o código HTTP dependem da execução:

```json
{"deliveryId":42,"status":"DELIVERED","attemptCount":1,
 "responseStatus":200,"errorMessage":null}
```

Um `FAILED` no corpo também pode acompanhar HTTP `200` da API: significa que o pedido foi processado, mas o destinatário não concluiu a entrega. O histórico público expõe o resultado resumido; o payload e o corpo da resposta externa ficam na entidade persistida, sem endpoint próprio de consulta.

### 2.2. Modelo persistido

![Figura 2 — Entidades Destination e Delivery](img/modelo-dados.svg)

*Figura 2. Relação um para muitos entre `Destination` e `Delivery`. O status é armazenado como texto; a estrutura não possui tabela de tentativas individuais.*

O `Destination` é criado ativo. `createdAt` e `updatedAt` são atualizados pelos callbacks da entidade; `Delivery` registra `createdAt` ao iniciar e `completedAt` ao finalizar. O registro inicial fica em `PROCESSING` com `attemptCount=0`, seguido de `DELIVERED` ou `FAILED`. A API desativa destinos por alteração de estado, sem operação de exclusão.

## 3. Arquitetura e tecnologias
A implementação usa Java 25 e Spring Boot 4.1.2. Spring Web MVC expõe os endpoints; Bean Validation verifica os campos de entrada; Spring Data JPA e Hibernate persistem entidades no PostgreSQL 17; SpringDoc 3.2.0 publica OpenAPI e Swagger UI; Resilience4j Retry 2.4.0 controla repetição de chamadas HTTP. Maven Wrapper padroniza o build. Docker Compose disponibiliza o banco e, no perfil `full`, a aplicação inteira.

A arquitetura separa responsabilidades. `DestinationController` recebe pedidos de cadastro e manutenção; `DestinationService` executa as regras; `DestinationRepository` acessa o banco. `EventController` recebe eventos e consulta entregas. `DeliveryService` valida o destino, cria o registro, coordena tentativas e grava o resultado. `WebhookHttpClient` constrói e envia a requisição POST por meio do cliente HTTP do Java, sem acessar o banco ou alterar entidades. `GlobalExceptionHandler` transforma falhas de validação e domínio em respostas HTTP estruturadas. `ApiKeyFilter` exige o cabeçalho `X-API-Key` nas rotas de destinos, eventos e entregas; a chave vem da variável de ambiente `API_KEY`.

![Figura 3 — Componentes e dependências](img/arquitetura.svg)

*Figura 3. Os filtros atuam antes dos controllers; serviços coordenam regras e persistência; o cliente HTTP só realiza o POST externo. O Retry é configurado no `DeliveryService`.*

| Componente | Responsabilidade observável |
| --- | --- |
| `ApiKeyFilter` e `EventBodyLimitFilter` | Autenticar as rotas de negócio e limitar o corpo de eventos antes de analisar JSON |
| Controllers e validação | Expor rotas, validar entradas e produzir respostas HTTP |
| `DestinationService` e `DestinationUrlPolicy` | Manter destinos e rejeitar URLs proibidas |
| `DeliveryService` | Persistir entrega inicial, aplicar Retry e gravar resultado final |
| `WebhookHttpClient` | Enviar POST, aplicar timeouts e limitar leitura da resposta |
| Repositórios JPA | Persistir destinos e entregas no PostgreSQL |

Essa separação protege o serviço contra acoplamento indevido entre comunicação e persistência. O Retry envolve apenas o envio externo. A gravação inicial e a final são duas operações transacionais independentes; o serviço não mantém uma transação aberta durante a espera entre tentativas. O esquema local usa `ddl-auto: update` para facilitar a demonstração, mas uma implantação real precisa de migrações versionadas. O banco e a aplicação usam configurações distintas de URL JDBC dentro e fora dos containers.

## 4. Padrões de reuso e resiliência
O principal mecanismo de reuso é o contrato de serviço. Aplicações produtoras se integram por HTTP e JSON, sem importar classes Java nem depender do domínio interno do Webhook Service. O destino é configurável e o payload permanece genérico; isso permite novos produtores e destinatários sem alterar o núcleo. A API versionada sob `/api/v1` e a documentação OpenAPI tornam a integração explícita. A separação por camadas e a injeção de dependências também favorecem testes e substituição de componentes.

O padrão de resiliência é Retry com até três tentativas, incluindo a inicial. A primeira repetição espera um segundo; a segunda, dois segundos. Respostas HTTP 408, 429 e 5xx são tratadas como potencialmente temporárias. Timeout e falha de conexão, representados por `IOException`, também são repetidos. HTTP 2xx conclui a entrega; outros códigos, como 404, falham sem repetição. Interrupção da thread encerra o processamento e preserva o sinal de interrupção.

Retry foi escolhido porque o problema imediato é recuperar falhas transitórias do destinatário sem exigir outra infraestrutura ou alterar o contrato da API. Uma nova chamada pode funcionar quando há indisponibilidade breve, limitação temporária ou perda de conexão; repetir um erro definitivo, como HTTP 404, apenas aumentaria a carga. O limite de três chamadas e o intervalo crescente controlam esse custo. A escolha também tem consequências: o produtor espera durante as tentativas, e a repetição pode entregar o mesmo evento mais de uma vez. Por isso, Retry melhora a chance de entrega, mas não garante processamento único nem substitui uma fila persistente. Outros mecanismos, como Circuit Breaker, tratam falhas recorrentes de maneira diferente e não foram necessários para demonstrar a recuperação pontual exigida neste trabalho.

O mecanismo é aplicado programaticamente por `Retry.decorateCallable`, diretamente sobre `WebhookHttpClient.send`. Isso evita depender de interceptação por anotação em um método chamado dentro da própria classe. O contador é incrementado em cada chamada efetiva. O resultado persistido usa a última resposta HTTP disponível. O cabeçalho `Retry-After` de uma resposta 429 ainda não altera a espera. O aumento de confiabilidade tem um limite: o destinatário pode processar o evento e perder a resposta, levando a um novo envio do mesmo payload.

O trecho abaixo resume a configuração presente em `DeliveryService`. A exceção `IOException` cobre falhas de conexão e timeout; o código HTTP é analisado porque respostas `4xx` e `5xx` não lançam exceção por si só.

```java
RetryConfig.<HttpResponse<String>>custom()
    .maxAttempts(maxAttempts)
    .intervalFunction(IntervalFunction.ofExponentialBackoff(
        initialWait.toMillis(), multiplier))
    .retryOnResult(response -> isTemporary(response.statusCode()))
    .retryOnException(error -> error instanceof IOException)
    .build();
```

| Resposta ou falha | Repetição | Estado ao terminar |
| --- | --- | --- |
| HTTP `2xx` | Não | `DELIVERED` |
| HTTP `408`, `429`, `5xx` ou `IOException` | Até três chamadas no total | `DELIVERED` se uma chamada posterior funcionar; senão `FAILED` |
| Outros códigos, como `302` e `404` | Não | `FAILED` |
| Resposta maior que 64 KB ou thread interrompida | Não | `FAILED` |

Para a sequência `500 → 500 → 200`, o registro final contém `DELIVERED`, `attemptCount=3` e `responseStatus=200`. As esperas de um e dois segundos ocorrem entre as chamadas; o processamento permanece síncrono.

## 5. Demonstração de reutilização
A demonstração usa dois produtores conceituais: vendas e agendamentos. Ambos chamam a mesma API, mas enviam tipos e payloads diferentes. O evento de vendas é `pedido_criado` com `orderId`. O evento de agendamento é `consulta_marcada` com `appointmentId`. Nenhum desses campos aparece como regra especial no código do serviço; ambos são apenas JSON encaminhado ao destino cadastrado.

O repositório inclui `demo/receiver.py`, um destinatário HTTP local, e `demo/demo.sh`, que cadastra dois destinos e envia os dois eventos. O destinatário responde 200 à primeira chamada, 500 às duas chamadas seguintes e 200 à quarta. Assim, a primeira entrega termina como `DELIVERED` após uma tentativa, e a segunda como `DELIVERED` após três tentativas. O terminal do destinatário imprime cada payload recebido, enquanto o script mostra as respostas da API. A demonstração evidencia tanto reuso em contextos distintos quanto recuperação de falha temporária.

Para reproduzir a demonstração na raiz de `webhook-service/`, use terminais separados:

```sh
docker compose up -d --wait
export API_KEY='chave-local-de-demonstracao'
WEBHOOK_ALLOW_PRIVATE_DESTINATIONS=true ./mvnw spring-boot:run
```

Com a API disponível, execute `python3 demo/receiver.py` em outro terminal e `bash demo/demo.sh` em um terceiro terminal que também tenha `API_KEY` definida. A permissão explícita para destinos privados é necessária porque o receptor de exemplo escuta em `127.0.0.1:8090`; o padrão da aplicação bloqueia esse endereço. O perfil `full` do Compose sobe aplicação e banco, mas o endereço local do contêiner não aponta para o receptor iniciado no computador. O roteiro acima usa a aplicação local para evitar essa diferença de rede.

A demonstração é uma prova de contrato em dois cenários, conduzida por um único script. Ela não constitui integração com dois sistemas completos. Cada contexto pode trocar o script por uma chamada HTTP equivalente sem alterar o serviço.

### 5.1. Proteções e limites

Todas as rotas de negócio exigem `X-API-Key`; chave ausente ou inválida recebe `401`. O filtro rejeita a requisição antes da leitura do corpo. Swagger UI e `/v3/api-docs` permanecem públicos. Como a chave é compartilhada, ela autoriza o acesso, mas não identifica individualmente o produtor.

O `EventBodyLimitFilter` aceita no máximo **1.048.576 bytes** no corpo completo de `POST /api/v1/events`. Ele verifica `Content-Length` e também lê no máximo um byte além do limite, cobrindo corpos sem tamanho declarado; excesso recebe `413`. O `WebhookHttpClient` usa `BodyHandlers.ofInputStream()` e lê até **65.537 bytes** da resposta. Se ultrapassar 65.536 bytes, a entrega termina em `FAILED`, conserva o código HTTP recebido e não persiste um corpo parcial.

No cadastro, na atualização e antes de cada envio, `DestinationUrlPolicy` exige HTTP ou HTTPS, host válido, porta permitida e ausência de credenciais e fragmento na URL. Por padrão, endereços locais, privados ou reservados identificados pela resolução DNS são rejeitados; o cliente não segue redirecionamentos. `WEBHOOK_ALLOW_PRIVATE_DESTINATIONS=true` é uma exceção deliberada para testes e demonstração local. Os logs registram ID da entrega, destino, tentativas, código HTTP ou tipo de falha e duração, sem chave, URL, payload ou corpo completo da resposta.

## 6. Verificação e resultados
Os testes JUnit 5 usam PostgreSQL real e um servidor HTTP local criado durante a execução. Há testes de contexto, persistência JPA, endpoints e Retry. O fluxo de API verifica cadastro, consulta, atualização, desativação, entrega bem-sucedida e consulta posterior do resultado. Os testes de erro verificam entrada inválida, URL malformada, payload ausente, JSON inválido, destino inexistente e status HTTP apropriado.

Os cenários de Retry cobrem sucesso após duas respostas 500, esgotamento em três respostas 500, falha 404 sem repetição, respostas 408 e 429 seguidas de sucesso, timeout, falha de conexão e rejeição de destino inativo ou ausente. Os testes inspecionam o registro persistido, incluindo estado inicial `PROCESSING`, contador final, status HTTP, corpo, erro e horário de conclusão. Para manter a suíte rápida, os testes reduzem as esperas e o timeout via propriedades de teste, sem mudar a política de produção.

| Grupo de teste | Evidência verificada |
| --- | --- |
| `WebhookApiTests` e `DestinationRepositoryTests` | Contrato básico da API, erros e persistência real |
| `DeliveryRetryTests` | Política de Retry, histórico final, timeout, conexão, redirecionamento e resposta excessiva |
| `ApiKeyFilterTests` e `EventBodyLimitTests` | Rejeições `401` e `413` |
| `DestinationUrlPolicyTests` e `DestinationUrlApiTests` | Bloqueio de endereços proibidos e rejeição via API |

O projeto não define percentual mínimo de cobertura. A suíte verifica os cenários listados, mas não mede carga, disponibilidade contínua ou resistência a falhas simultâneas de banco e rede.

Em 28/11/2026, com o PostgreSQL do Compose ativo, `./mvnw test` concluiu **18 testes, sem falhas ou erros**. O comando `docker compose --profile full up -d --build --wait` está disponível para executar aplicação e banco em contêineres, mas essa modalidade não foi revalidada nesta revisão. Os testes demonstram os casos definidos; não substituem testes de carga, segurança, falha do banco durante a entrega ou redes com latência variável.

## 7. Conclusão e limites
O serviço desenvolvido permite reutilizar o mesmo mecanismo de entrega de eventos em contextos diferentes. A API documentada, o destino configurável e o payload genérico reduzem a necessidade de duplicar lógica de HTTP, cadastro e Retry em cada aplicação produtora. A separação entre serviço de entrega, cliente HTTP e repositórios facilita evolução e testes. O padrão Retry demonstrou recuperação de falhas temporárias sem repetir erros definitivos como HTTP 404.

As principais limitações são a execução síncrona, uso de uma única API Key compartilhada, inexistência de fila e falta de deduplicação. A entrega tem semântica de pelo menos uma vez: um destinatário pode receber o mesmo evento mais de uma vez. O identificador `deliveryId` poderia ser enviado em um cabeçalho para apoiar idempotência no destinatário, mas esse cabeçalho ainda não é enviado. O histórico conserva o resultado final e a última resposta disponível; não guarda cada tentativa em uma entidade própria.

A validação de URLs reduz o risco de SSRF, mas não elimina DNS rebinding: a política resolve e verifica o host, enquanto o cliente HTTP pode resolvê-lo novamente ao conectar. Uma implantação exposta a consumidores não confiáveis precisaria restringir a saída de rede ou fixar o IP previamente validado. O esquema usa `ddl-auto: update`, adequado ao ambiente de demonstração; em produção seriam necessárias migrações versionadas, credenciais próprias, rotação de chaves, monitoramento e políticas de timeout fundamentadas em medições.

O trabalho mostra que reuso por serviço depende tanto do contrato público quanto de limites claros entre componentes internos. A configuração externa permite ajustar comportamento sem recompilar, enquanto os testes verificam que o núcleo preserva a política definida. A demonstração de vendas e agendamentos apresenta a mesma solução em dois cenários sem regras de negócio embutidas no serviço.

## Referências do projeto

- Enunciado “Trabalho 2 – Desenvolvimento de Serviço Reutilizável”, QXD0068, disponível na pasta principal do projeto.
- Código-fonte e configuração em `src/main/`; testes em `src/test/`; execução em `README.md`.
- Contrato OpenAPI produzido pela aplicação em `/v3/api-docs`; explicação complementar em `docs/arquitetura.md` e roteiro em `docs/demonstracao.md`.
