#!/usr/bin/env bash
# Package once on a GitHub-hosted Linux runner, with no access to environment secrets.
set -euo pipefail
release=$1
[[ $release =~ ^[0-9a-f]{40}-[0-9]+-[0-9]+$ ]]
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/web" "$work/gateway"
cp apps/web/gateway.mjs "$work/gateway/"
cp infra/stack/{nginx.conf,local.conf} "$work/web/"
cat >"$work/gateway/Dockerfile" <<'EOF'
FROM node:22-alpine
COPY gateway.mjs /app/gateway.mjs
USER node
CMD ["node","/app/gateway.mjs"]
EOF
cat >"$work/web/Dockerfile" <<'EOF'
FROM nginx:stable-alpine
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY local.conf /etc/nginx/listener.conf
COPY dist/ /usr/share/nginx/html/
EOF
(cd apps/web && npm ci && VITE_M3_INTEGRATION_APPROVED=true npm run build)
cp -r apps/web/dist "$work/web/"
echo "$release" > "$work/web/dist/release.txt"
for svc in platform seats rooms maintenance; do
  ./services/platform/mvnw -B -ntp -f "services/$svc/pom.xml" -Dmaven.test.skip=true package
  mkdir "$work/$svc"
  cp services/"$svc"/target/*.jar "$work/$svc/app.jar"
  cat >"$work/$svc/Dockerfile" <<'EOF'
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY app.jar .
USER 10001:10001
ENTRYPOINT ["java","-jar","app.jar"]
EOF
done
docker pull postgres:17.11-alpine
images=(postgres:17.11-alpine)
for svc in platform seats rooms maintenance gateway web; do
  tag=campusflow/$svc:$release
  docker build --label "org.opencontainers.image.revision=${release%%-*}" -t "$tag" "$work/$svc"
  images+=("$tag")
done
export CF_RELEASE=$release
bash infra/delivery/prepare.sh "$work/host"
(
  cd "$work/host"
  compose() { docker compose --env-file infra/stack/.env -p cf-ci -f infra/stack/compose.yml -f infra/delivery/release.yml "$@"; }
  compose up -d --pull never --no-build
  compose exec -T --user postgres db test -r /docker-entrypoint-initdb.d/10-campusflow.sh
  bash infra/delivery/smoke.sh "$release"
  compose exec -T -e BACKUP_DIR=/tmp/ci-snapshots backup sh /backup.sh once
)
docker save "${images[@]}" | gzip -1 > images.tar.gz
sha256sum images.tar.gz
