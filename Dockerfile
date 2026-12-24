# Servidor relay + dashboard, listo para Render/Railway/Fly o cualquier host
# con Docker. Escucha en $PORT (lo inyecta la plataforma) o 8080.
FROM node:20-alpine
WORKDIR /app
COPY server/package.json server/package-lock.json* ./server/
RUN cd server && npm install --omit=dev
COPY server/ ./server/
COPY public/ ./public/
WORKDIR /app/server
EXPOSE 8080
CMD ["node", "server.js"]
