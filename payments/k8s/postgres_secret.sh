kubectl create secret generic payments-db-secret \
  --from-literal=DB_PASSWORD=payments \
  -n payments