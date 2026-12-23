FROM node:22-alpine AS build
WORKDIR /build
COPY package.json package-lock.json ./
RUN npm ci
COPY gateway.mjs index.html tsconfig.json vite.config.ts ./
COPY agent ./agent
COPY src ./src
ARG VITE_M3_INTEGRATION_APPROVED=false
RUN VITE_M3_INTEGRATION_APPROVED=$VITE_M3_INTEGRATION_APPROVED npm run build
FROM nginx:stable-alpine
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /build/dist /usr/share/nginx/html
EXPOSE 80
