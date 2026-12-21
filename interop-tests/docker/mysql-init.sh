#!/bin/bash
set -e

# Fix MySQL 8 auth plugin for interop compatibility
# MySQL 8 defaults to caching_sha2_password which some clients don't support
mysql_cmd="mysql -uroot -p${MYSQL_ROOT_PASSWORD}"

# Wait for MySQL to be ready
until ${mysql_cmd} -e "SELECT 1" >/dev/null 2>&1; do
  sleep 1
done

# Change root auth plugin to mysql_native_password
${mysql_cmd} -e "ALTER USER 'root'@'localhost' IDENTIFIED WITH mysql_native_password BY '${MYSQL_ROOT_PASSWORD}';"
${mysql_cmd} -e "ALTER USER 'root'@'%' IDENTIFIED WITH mysql_native_password BY '${MYSQL_ROOT_PASSWORD}';"
${mysql_cmd} -e "FLUSH PRIVILEGES;"

echo "MySQL auth plugin fixed to mysql_native_password"
