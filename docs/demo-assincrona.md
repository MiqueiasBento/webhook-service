# Demonstração da entrega assíncrona

1. Na raiz de `webhook-service/`, inicie o banco com `docker compose up -d --wait`.
2. Defina `API_KEY` em `.env` ou no ambiente. Para o receptor local, inicie a aplicação com `WEBHOOK_ALLOW_PRIVATE_DESTINATIONS=true ./mvnw spring-boot:run`.
3. Em outro terminal, execute `python3 demo/receiver.py`. Se utilizar o receptor independente da pasta irmã `destino-demo/`, execute `python3 ../destino-demo/app.py` e use `RECEIVER_URL=http://127.0.0.1:8091/webhook` nos comandos seguintes.
4. Execute `bash demo/demo.sh` para a modalidade síncrona e `python3 demo/demo-async.py` para a assíncrona.

O script assíncrono imprime o tempo e o corpo do `202/PENDING`, consulta periodicamente `GET /api/v1/deliveries/{id}` por até 30 segundos e verifica o estado final persistido. Vendas conclui em uma tentativa; agendamentos recebe `500, 500, 200` e conclui em três. Use `API_BASE` e `RECEIVER_URL` para alterar endereços e `DEMO_TIMEOUT` para alterar o limite de espera da demonstração.
