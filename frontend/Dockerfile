# ─── Stage 1: build the Vite bundle ─────────────────────────────────
# Multi-stage: the previous one-stage Dockerfile ran `npm run dev` in
# production, which shipped the full Vite dev server (HMR, source maps,
# node_modules) in the image. The runtime image here is static files
# served by Nginx — ~15 MB vs ~500 MB, and zero node process at runtime.
FROM node:20-alpine AS build
WORKDIR /app

# Copy manifests first so `npm ci` caches across source-only changes.
COPY package.json package-lock.json* ./
RUN npm ci --no-audit --no-fund

COPY . .

# Vite reads VITE_* env at build time; pass VITE_API_URL at docker build
# or let it default to a same-origin relative path (see frontend/src/services/api.js).
ARG VITE_API_URL=""
ENV VITE_API_URL=${VITE_API_URL}

RUN npm run build

# ─── Stage 2: serve the static bundle via Nginx ─────────────────────
FROM nginx:1.27-alpine

# Nginx serves the SPA. Fallback-to-index.html so client-side routes work.
COPY --from=build /app/dist /usr/share/nginx/html
COPY <<'EOF' /etc/nginx/conf.d/default.conf
server {
    listen 3000;
    server_name _;
    root /usr/share/nginx/html;
    index index.html;
    location / {
        try_files $uri $uri/ /index.html;
    }
    # Long cache for hashed assets, no cache for the HTML entry.
    location ~* \.(?:js|css|png|jpg|jpeg|gif|ico|svg|woff2?)$ {
        expires 30d;
        add_header Cache-Control "public, immutable";
    }
    location = /index.html {
        add_header Cache-Control "no-store";
    }
}
EOF

EXPOSE 3000
# nginx:alpine's default CMD already starts nginx in the foreground.
