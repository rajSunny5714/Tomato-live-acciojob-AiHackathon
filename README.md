# Tomato-live-acciojob-AiHackathon
Tomato Live: order dispatch and live tracking backend - Accio Job India AI Open Hackathon

A real-time grocery delivery backend built with Java, Spring Boot, MySQL, Redis, and AI-powered features. It supports order creation, secure authentication, asynchronous rider dispatch, live rider location tracking, payment verification, and real-time order status updates.

Designed to demonstrate scalable backend architecture, reliable order processing, concurrency handling, and intelligent delivery management.


# Tomato Live

## Run locally (Java 17, Maven, Docker, Node 18+)
    docker compose up -d                 # MySQL (wait ~30s)
    cd backend && EVAL_ENABLED=true mvn spring-boot:run
    cd frontend && npm install && npm run dev   # http://localhost:5173

Windows PowerShell: `$env:EVAL_ENABLED="true"; mvn spring-boot:run`
API docs: http://localhost:8080/docs

Env: DB_URL, DB_USER, DB_PASSWORD, JWT_SECRET (32+ chars), WEBHOOK_SECRET, EVAL_ENABLED, ADMIN_PASSWORD, ANTHROPIC_API_KEY.

## Bodies
- Order: `{"restaurant_id":2,"items":[{"name":"Pizza","qty":1,"price":250}],"lat":28.70,"lng":77.13}`
- Status: `{"status":"ACCEPTED"}` · Location: `{"lat":28.70,"lng":77.13}`
- Support: `{"order_id":1,"question":"Why is it late?"}`

## Flow
create actors → order → signed payment webhook → ACCEPTED → READY → rider polls offers → accept → PICKED_UP → DELIVERED

## Design notes
- **Double assignment:** each dispatch and accept transaction locks the order row (`FOR UPDATE`), so only one offer is pending and one rider is set. Capacity is reserved with a conditional `UPDATE ... WHERE load_count<capacity`.
- **Late accept:** accept checks `expires_at` under the same lock and returns 409 OFFER_EXPIRED. The worker releases the capacity and offers the next rider.
- **Queue:** `dispatch_jobs` table polled by a scheduled worker, never inside HTTP. It survives restarts.
- **Location scaling:** one in-place update per ping (no history). 100 riders = 20 writes/s. At much larger scale, move to Redis GEO.

## Limits
No integration tests or simulator yet. Item prices come from the client (there is no menu). SSE pushes by polling every 2s. Eval endpoint is open when enabled.