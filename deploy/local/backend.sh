#!/bin/sh
set -eu
umask 077
config_dir=$(mktemp -d)
# 容器中的回环地址只指向容器自身。只改写 JDBC 地址，保留浏览器侧 URL。
sed -E 's#(jdbc:postgresql://)(localhost|127\.0\.0\.1|\[::1\])([:/])#\1host.docker.internal\3#g' \
  /opt/paimeng/application-local.yml > "$config_dir/application-local.yml"
exec java -jar /opt/paimeng/app.jar "--spring.config.additional-location=$config_dir/"
