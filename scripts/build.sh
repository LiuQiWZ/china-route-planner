#!/usr/bin/env sh
set -eu
cd "$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)"
(
  cd frontend
  npm ci
  npm run build
)
mvn -B -f backend/pom.xml -Pwith-frontend clean package
mkdir -p dist
cp backend/target/route-planner.jar dist/route-planner.jar
printf '%s\n' "$(pwd)/dist/route-planner.jar"
