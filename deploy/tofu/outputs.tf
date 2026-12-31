output "connect_github" {
  value       = "${local.url}/github/setup"
  description = "Open this, sign in and follow the page."
}

output "dns_records" {
  value = {
    for d in google_firebase_hosting_custom_domain.site : d.custom_domain => distinct([
      for r in flatten(d.required_dns_updates[*].desired[*].records) : "${r.required_action} ${r.domain_name} ${r.type} ${r.rdata}"
    ])
  }
  description = "What to change at your domain's DNS provider, for the website on your own domain. Empty lists: nothing left to do."
}

output "github_secrets" {
  value = merge([
    for k, d in local.deployers : {
      "${k == "release" ? "GCP" : "PREVIEW"}_WORKLOAD_IDENTITY_PROVIDER" = google_iam_workload_identity_pool_provider.github[k].name
      "${k == "release" ? "GCP" : "PREVIEW"}_SERVICE_ACCOUNT"            = google_service_account.github[k].email
    }
  ]...)
  description = "Secrets to set in the GitHub repository that deploys. No keys: they only name accounts."
}

output "image_repository" {
  value       = one([for r in google_artifact_registry_repository.releases : "${r.registry_uri}/dittospace"])
  description = "For image_repository in deploy.yaml, if you deploy from GitHub."
}
