{{/* Nhãn chung theo khuyến nghị của Kubernetes (instance nằm trong shop.selector – không lặp khóa) */}}
{{- define "shop.labels" -}}
app.kubernetes.io/part-of: shop
app.kubernetes.io/managed-by: {{ .root.Release.Service }}
helm.sh/chart: {{ .root.Chart.Name }}-{{ .root.Chart.Version }}
{{- end }}

{{/* Nhãn chọn pod của một thành phần (không đổi giữa các phiên bản – selector của Deployment là bất biến) */}}
{{- define "shop.selector" -}}
app.kubernetes.io/name: {{ .name }}
app.kubernetes.io/instance: {{ .root.Release.Name }}
{{- end }}

{{/* Ảnh của một service: <registry><prefix><tên>:<tag> */}}
{{- define "shop.image" -}}
{{ .root.Values.image.registry }}{{ .root.Values.image.prefix }}{{ .name }}:{{ .root.Values.image.tag }}
{{- end }}

{{/* Tên biến URL mà Gateway đọc: auth-service → AUTH_SERVICE_URL */}}
{{- define "shop.urlEnv" -}}
{{ . | replace "-" "_" | upper }}_URL
{{- end }}

{{/* Số bản sao: replicas.<tên> > services.<tên>.replicas > defaultReplicas */}}
{{- define "shop.replicas" -}}
{{- $override := index .root.Values.replicas .name -}}
{{- if $override -}}{{ $override }}{{- else if .svc.replicas -}}{{ .svc.replicas }}{{- else -}}{{ .root.Values.defaultReplicas }}{{- end -}}
{{- end }}

{{/* Bảo mật container cho JVM: không root, không leo thang quyền, hệ thống file chỉ đọc (/tmp là emptyDir) */}}
{{- define "shop.jvmSecurityContext" -}}
runAsNonRoot: true
runAsUser: 1001
runAsGroup: 1001
allowPrivilegeEscalation: false
readOnlyRootFilesystem: true
capabilities:
  drop: [ALL]
seccompProfile:
  type: RuntimeDefault
{{- end }}

{{/* initContainer chờ một cổng TCP mở (thay cho depends_on của compose) */}}
{{- define "shop.waitFor" -}}
- name: wait-{{ .host }}
  image: {{ .root.Values.waitImage }}
  command: ["sh", "-c", "until nc -z -w 2 {{ .host }} {{ .port }}; do echo 'chờ {{ .host }}:{{ .port }}'; sleep 2; done"]
  securityContext:
    runAsNonRoot: true
    runAsUser: 65534
    allowPrivilegeEscalation: false
    readOnlyRootFilesystem: true
    capabilities:
      drop: [ALL]
  resources:
    requests: { cpu: 5m, memory: 8Mi }
    limits: { memory: 16Mi }
{{- end }}

{{/* SQL tạo database còn thiếu cho mọi service có "db" trong values (chạy lại an toàn, giống infra/postgres/init.sql) */}}
{{- define "shop.initSql" -}}
{{- $dbs := list }}
{{- range $name, $svc := .Values.services }}{{- if $svc.db }}{{- $dbs = append $dbs (printf "'%s'" $svc.db) }}{{- end }}{{- end -}}
SELECT 'CREATE DATABASE ' || name
FROM unnest(ARRAY[{{ $dbs | join ", " }}]) AS name
WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = name)
\gexec
{{- end }}
