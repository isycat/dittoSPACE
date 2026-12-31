# Lets the GitHub Actions of one repository deploy (.github/workflows/deploy.yml), without any key: Google trusts what
# GitHub says about a run. Only with deploy_repository_id.

locals {
  github_deploy = var.deploy_repository_id != 0
  workflow      = "assertion.workflow_ref.contains('/.github/workflows/deploy.yml@')"

  # Each has a pool of its own, so that a run for the preview can never act as the account that deploys the server.
  deployers = local.github_deploy ? merge(
    { release = {
      account = "dittospace-deploy"
      runs    = "assertion.ref_type == 'tag' && assertion.ref.startsWith('refs/tags/release-') && ${local.workflow}"
      service = "roles/run.developer"
    } },
    var.preview != null ? { preview = {
      account = "dittospace-preview-deploy"
      runs    = "assertion.ref == 'refs/heads/main' && assertion.event_name == 'push' && ${local.workflow}"
      service = "roles/run.viewer"
    } } : {}
  ) : {}
}

resource "google_iam_workload_identity_pool" "github" {
  for_each                  = local.deployers
  workload_identity_pool_id = "dittospace-${each.key}"
  display_name              = "dittoSPACE ${each.key}"
  depends_on                = [google_project_service.api]
}

resource "google_iam_workload_identity_pool_provider" "github" {
  for_each                           = local.deployers
  workload_identity_pool_id          = google_iam_workload_identity_pool.github[each.key].workload_identity_pool_id
  workload_identity_pool_provider_id = "github"
  display_name                       = "GitHub"
  attribute_mapping = {
    "google.subject"          = "assertion.sub"
    "attribute.repository_id" = "assertion.repository_id"
  }
  attribute_condition = "assertion.repository_id == '${var.deploy_repository_id}' && ${each.value.runs}"
  oidc {
    issuer_uri = "https://token.actions.githubusercontent.com"
  }
}

resource "google_service_account" "github" {
  for_each     = local.deployers
  account_id   = each.value.account
  display_name = "dittoSPACE ${each.key} from GitHub"
  depends_on   = [google_project_service.api]
}

resource "google_service_account_iam_member" "github" {
  for_each           = local.deployers
  service_account_id = google_service_account.github[each.key].name
  role               = "roles/iam.workloadIdentityUser"
  member             = "principalSet://iam.googleapis.com/${google_iam_workload_identity_pool.github[each.key].name}/attribute.repository_id/${var.deploy_repository_id}"
}

# Both publish a website.

resource "google_project_iam_custom_role" "website" {
  count       = local.github_deploy ? 1 : 0
  role_id     = "dittospaceWebsiteDeploy"
  title       = "dittoSPACE website deploy"
  permissions = ["firebase.clients.get", "firebasehosting.sites.get", "firebasehosting.sites.update", "serviceusage.services.use"]
  depends_on  = [google_project_service.api]
}

resource "google_project_iam_member" "website" {
  for_each = local.deployers
  project  = var.project
  role     = google_project_iam_custom_role.website[0].name
  member   = google_service_account.github[each.key].member
}

resource "google_cloud_run_v2_service_iam_member" "github" {
  for_each = local.deployers
  name     = google_cloud_run_v2_service.server.name
  location = var.region
  role     = each.value.service
  member   = google_service_account.github[each.key].member
}

# A release also starts the new server, as the server's account.

resource "google_service_account_iam_member" "act_as_server" {
  count              = local.github_deploy ? 1 : 0
  service_account_id = google_service_account.server.name
  role               = "roles/iam.serviceAccountUser"
  member             = google_service_account.github["release"].member
}

# The registry that releases send the server's image to.

resource "google_artifact_registry_repository" "releases" {
  count                  = local.github_deploy ? 1 : 0
  repository_id          = "dittospace"
  location               = var.region
  format                 = "DOCKER"
  cleanup_policy_dry_run = false
  dynamic "cleanup_policies" {
    for_each = local.keep_two_images
    content {
      id     = cleanup_policies.key
      action = cleanup_policies.value.action
      dynamic "condition" {
        for_each = cleanup_policies.value.condition[*]
        content {
          tag_state  = condition.value.tag_state
          older_than = condition.value.older_than
        }
      }
      dynamic "most_recent_versions" {
        for_each = cleanup_policies.value.newest[*]
        content {
          keep_count = most_recent_versions.value
        }
      }
    }
  }
  depends_on = [google_project_service.api]
}

resource "google_artifact_registry_repository_iam_member" "github" {
  count      = local.github_deploy ? 1 : 0
  repository = google_artifact_registry_repository.releases[0].name
  location   = var.region
  role       = "roles/artifactregistry.writer"
  member     = google_service_account.github["release"].member
}

# Releases decide which image runs, so `tofu apply` keeps the one that is there.
data "google_cloud_run_v2_service" "live" {
  count    = local.github_deploy ? 1 : 0
  name     = "dittospace"
  location = var.region
}
