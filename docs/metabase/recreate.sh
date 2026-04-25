#!/usr/bin/env bash
# Recria o dashboard "Perp Positions — Live" no Metabase a partir dos JSONs
# exportados em docs/metabase/. Uso:
#   MB_URL=http://localhost:3100 MB_USER=admin@arbbot.local MB_PASS='arbbot123!' \
#     ./docs/metabase/recreate.sh
#
# Depende de: curl, python3, jq.
set -euo pipefail

MB_URL="${MB_URL:-http://localhost:3100}"
MB_USER="${MB_USER:?defina MB_USER}"
MB_PASS="${MB_PASS:?defina MB_PASS}"
DB_NAME="${MB_DB_NAME:-arbbot}"
DIR="$(cd "$(dirname "$0")" && pwd)"

session() {
  curl -fsS -X POST "$MB_URL/api/session" -H 'Content-Type: application/json' \
    -d "{\"username\":\"$MB_USER\",\"password\":\"$MB_PASS\"}" | jq -r .id
}

S=$(session)
DB_ID=$(curl -fsS -H "X-Metabase-Session: $S" "$MB_URL/api/database" \
  | jq -r ".data[] | select(.name==\"$DB_NAME\") | .id")
echo "session ok, database '$DB_NAME' id=$DB_ID"

declare -A NEW_IDS
for f in "$DIR"/card-*.json; do
  payload=$(jq --argjson db "$DB_ID" '
    {name, display, visualization_settings, dataset_query, description}
    | .dataset_query.database = $db' "$f")
  id=$(curl -fsS -X POST -H "X-Metabase-Session: $S" -H 'Content-Type: application/json' \
        -d "$payload" "$MB_URL/api/card" | jq -r .id)
  old=$(jq -r .id "$f")
  NEW_IDS[$old]=$id
  echo "card $old -> $id"
done

dpay=$(jq '{name, description}' "$DIR/perp-positions-live-dashboard.json")
DASH=$(curl -fsS -X POST -H "X-Metabase-Session: $S" -H 'Content-Type: application/json' \
        -d "$dpay" "$MB_URL/api/dashboard" | jq -r .id)
echo "dashboard id=$DASH"

# Reescreve dashcards com novos card_ids
cards_json=$(jq --argjson m "$(printf '{'; first=1; for k in "${!NEW_IDS[@]}"; do
    [ $first -eq 0 ] && printf ','; printf '"%s":%s' "$k" "${NEW_IDS[$k]}"; first=0; done; printf '}')" '
  {cards: (.dashcards // .cards | map({
    id: -(.id // 1),
    card_id: ($m[(.card_id|tostring)] // .card_id),
    row, col, size_x, size_y,
    visualization_settings, parameter_mappings: (.parameter_mappings // [])
  }))}' "$DIR/perp-positions-live-dashboard.json")

curl -fsS -X PUT -H "X-Metabase-Session: $S" -H 'Content-Type: application/json' \
  -d "$cards_json" "$MB_URL/api/dashboard/$DASH/cards" | jq '.cards | length' \
  | xargs -I{} echo "cards no dashboard: {}"

echo "OK -> $MB_URL/dashboard/$DASH"
