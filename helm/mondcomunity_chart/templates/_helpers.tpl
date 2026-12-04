{{/* 노드 장애 시 빠르게 축출되도록 기본 toleration(300s)을 덮어쓴다 */}}
{{- define "mondcomunity.nodeFailureTolerations" -}}
- key: node.kubernetes.io/not-ready
  operator: Exists
  effect: NoExecute
  tolerationSeconds: {{ .Values.nodeFailure.tolerationSeconds }}
- key: node.kubernetes.io/unreachable
  operator: Exists
  effect: NoExecute
  tolerationSeconds: {{ .Values.nodeFailure.tolerationSeconds }}
{{- end -}}
