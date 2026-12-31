data "google_project" "this" {
  depends_on = [google_project_service.api]
}

locals {
  run_url   = "https://dittospace-${data.google_project.this.number}.${var.region}.run.app"
  url       = var.public_url != "" ? trimsuffix(var.public_url, "/") : local.run_url
  from_ghcr = startswith(var.image, "ghcr.io/")
  image     = local.from_ghcr ? "${google_artifact_registry_repository.ghcr[0].registry_uri}/${trimprefix(var.image, "ghcr.io/")}" : var.image
  domain    = split("/", trimprefix(local.url, "https://"))[0]
  indexes   = jsondecode(file("${path.module}/../firestore.indexes.json")).indexes

  # Old server images are deleted, except the newest two. A policy with "KEEP" wins over one with "DELETE".
  keep_two_images = {
    keep-latest-2     = { action = "KEEP", newest = 2, condition = null }
    delete-old-images = { action = "DELETE", newest = null, condition = { tag_state = "ANY", older_than = "3600s" } }
  }

  # Secrets that the server fills in by itself. Terraform only makes the empty containers.
  secrets = toset(concat(["dittospace-data-app", "dittospace-events-app"], var.ai_enabled ? ["dittospace-wake-tokens"] : []))
}

resource "google_project_service" "api" {
  for_each = toset(concat([
    "artifactregistry.googleapis.com",
    "billingbudgets.googleapis.com",
    "cloudbilling.googleapis.com",
    "cloudresourcemanager.googleapis.com",
    "firebase.googleapis.com",
    "firebaserules.googleapis.com",
    "firestore.googleapis.com",
    "iam.googleapis.com",
    "identitytoolkit.googleapis.com",
    "run.googleapis.com",
    "secretmanager.googleapis.com",
    "securetoken.googleapis.com",
    "serviceusage.googleapis.com",
    "storage.googleapis.com",
    ], local.hosting ? ["firebasehosting.googleapis.com"] : [],
  local.github_deploy ? ["iamcredentials.googleapis.com", "sts.googleapis.com"] : []))
  service            = each.value
  disable_on_destroy = false
}

# The account the server runs as, and all that it may do.

resource "google_service_account" "server" {
  account_id   = "dittospace-run"
  display_name = "dittoSPACE server"
  depends_on   = [google_project_service.api]
}

resource "google_project_iam_custom_role" "session" {
  role_id     = "dittospaceSession"
  title       = "dittoSPACE session check"
  permissions = ["firebaseauth.users.get", "firebaseauth.users.update", "firebaseauth.users.createSession"]
  depends_on  = [google_project_service.api]
}

resource "google_project_iam_member" "server" {
  for_each = {
    firestore = { role = "roles/datastore.user", only = "projects/${var.project}/databases/dittospace" }
    session   = { role = google_project_iam_custom_role.session.name, only = null }
  }
  project = var.project
  role    = each.value.role
  member  = google_service_account.server.member
  dynamic "condition" {
    for_each = each.value.only[*]
    content {
      title      = "Only the database of dittoSPACE"
      expression = "resource.name == \"${condition.value}\""
    }
  }
}

# Chat, in Firestore. Browsers read it directly, within the rules.

resource "google_firestore_database" "chat" {
  name                    = "dittospace"
  location_id             = var.region
  type                    = "FIRESTORE_NATIVE"
  delete_protection_state = var.allow_delete ? "DELETE_PROTECTION_DISABLED" : "DELETE_PROTECTION_ENABLED"
  deletion_policy         = "DELETE"
  depends_on              = [google_project_service.api]
}

resource "google_firestore_index" "chat" {
  for_each = {
    for i in local.indexes : join("-", concat([i.collectionGroup], [for f in i.fields : f.fieldPath])) => i
  }
  database    = google_firestore_database.chat.name
  collection  = each.value.collectionGroup
  query_scope = each.value.queryScope
  dynamic "fields" {
    for_each = each.value.fields
    content {
      field_path   = fields.value.fieldPath
      order        = lookup(fields.value, "order", null)
      array_config = lookup(fields.value, "arrayConfig", null)
    }
  }
}

resource "google_firebaserules_ruleset" "chat" {
  source {
    files {
      name    = "firestore.rules"
      content = file("${path.module}/../firestore.rules")
    }
  }
  depends_on = [google_firestore_database.chat]
  lifecycle {
    create_before_destroy = true
  }
}

resource "google_firebaserules_release" "chat" {
  name         = "cloud.firestore/${google_firestore_database.chat.name}"
  ruleset_name = google_firebaserules_ruleset.chat.name
}

# Pictures and files.

resource "google_storage_bucket" "files" {
  name                        = "${var.project}-dittospace"
  location                    = var.region
  uniform_bucket_level_access = true
  public_access_prevention    = "enforced"
  force_destroy               = var.allow_delete
  depends_on                  = [google_project_service.api]
}

resource "google_storage_bucket_iam_member" "server" {
  bucket = google_storage_bucket.files.name
  role   = "roles/storage.objectUser"
  member = google_service_account.server.member
}

# GitHub App keys and robot tokens. No value ever passes through Terraform or its state file.

resource "google_secret_manager_secret" "server" {
  for_each  = local.secrets
  secret_id = each.value
  replication {
    user_managed {
      replicas {
        location = var.region
      }
    }
  }
  depends_on = [google_project_service.api]
}

resource "google_secret_manager_secret_iam_member" "server" {
  for_each = {
    for pair in setproduct(local.secrets, ["roles/secretmanager.secretAccessor", "roles/secretmanager.secretVersionAdder"]) :
    "${pair[0]} ${pair[1]}" => { secret = pair[0], role = pair[1] }
  }
  secret_id = google_secret_manager_secret.server[each.value.secret].id
  role      = each.value.role
  member    = google_service_account.server.member
}

# Sign-in, with Firebase Authentication.

resource "google_firebase_project" "this" {
  provider   = google-beta
  project    = var.project
  depends_on = [google_project_service.api]
}

resource "google_firebase_web_app" "web" {
  provider     = google-beta
  project      = google_firebase_project.this.project
  display_name = "dittoSPACE"
}

data "google_firebase_web_app_config" "web" {
  provider   = google-beta
  project    = google_firebase_project.this.project
  web_app_id = google_firebase_web_app.web.app_id
}

resource "google_identity_platform_config" "this" {
  project = google_firebase_project.this.project
  authorized_domains = distinct(concat([
    "${var.project}.firebaseapp.com",
    "${var.project}.web.app",
    trimprefix(local.run_url, "https://"),
    local.domain,
  ], var.sign_in_domains, local.hosting ? ["${var.hosting_site}.web.app"] : [], var.preview[*].domain))
}

# The server. An image on GitHub's registry comes in through Artifact Registry, because Cloud Run can't fetch it directly.

resource "google_artifact_registry_repository" "ghcr" {
  count         = local.from_ghcr ? 1 : 0
  repository_id = "dittospace-ghcr"
  location      = var.region
  format        = "DOCKER"
  mode          = "REMOTE_REPOSITORY"
  remote_repository_config {
    docker_repository {
      custom_repository {
        uri = "https://ghcr.io"
      }
    }
  }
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

resource "google_cloud_run_v2_service" "server" {
  name                 = "dittospace"
  location             = var.region
  ingress              = "INGRESS_TRAFFIC_ALL"
  invoker_iam_disabled = true # anybody may open the sign-in page; dittoSPACE decides who gets in
  deletion_protection  = false

  template {
    labels                           = local.github_deploy ? data.google_cloud_run_v2_service.live[0].template[0].labels : null
    service_account                  = google_service_account.server.email
    timeout                          = "60s"
    max_instance_request_concurrency = 40
    scaling {
      min_instance_count = 0
      max_instance_count = 1
    }
    containers {
      image = local.github_deploy ? data.google_cloud_run_v2_service.live[0].template[0].containers[0].image : local.image
      resources {
        limits            = { cpu = "1", memory = "256Mi" }
        cpu_idle          = true
        startup_cpu_boost = false
      }
      dynamic "env" {
        for_each = merge({
          DS_PUBLIC_URL          = local.url
          DS_MAIN_URL            = trimsuffix(var.main_url, "/")
          DS_FIREBASE_PROJECT_ID = var.project
          DS_FIREBASE_API_KEY    = data.google_firebase_web_app_config.web.api_key
          DS_FIRESTORE_PROJECT   = var.project
          DS_FIRESTORE_DB        = google_firestore_database.chat.name
          DS_IMAGES_BUCKET       = google_storage_bucket.files.name
          DS_DATA_REPO           = var.data_repo
          DS_DATA_APP_SECRET     = "projects/${var.project}/secrets/dittospace-data-app"
          DS_EVENTS_APP_SECRET   = "projects/${var.project}/secrets/dittospace-events-app"
          DS_OWNER_ID            = var.owner.handle
          DS_OWNER_NAME          = var.owner.name
          DS_OWNER_GOOGLE        = var.owner.google
          DS_AUTH_PROVIDERS      = var.github_sign_in ? "google,github" : "google"
          DS_AI_ENABLED          = tostring(var.ai_enabled)
          DS_SEARCH_ENGINES      = tostring(var.search_engines)
          DS_PRIVACY_CONTACT     = var.privacy_contact
          DS_SIGN_IN_DOMAINS     = join(",", var.sign_in_domains)
          DS_TRUSTED_PROXIES     = join(",", var.trusted_proxies)
          DS_FEEDBACK_SITES      = join(",", var.feedback_sites)
          DS_UPDATE_GCS          = "${google_storage_bucket.files.name}/companion-releases/"
        }, var.ai_enabled ? { DS_WAKE_SECRET = "projects/${var.project}/secrets/dittospace-wake-tokens" } : {}, var.extra_settings)
        content {
          name  = env.key
          value = env.value
        }
      }
    }
  }

  depends_on = [
    google_project_iam_member.server,
    google_secret_manager_secret_iam_member.server,
    google_storage_bucket_iam_member.server,
    google_firebaserules_release.chat,
  ]

  # Which version has the visitors is decided by deploy/deploy.mjs, if you use it. Without it, that is always the newest.
  lifecycle {
    ignore_changes = [traffic]
  }
}

resource "google_billing_budget" "this" {
  count           = var.monthly_budget > 0 ? 1 : 0
  billing_account = data.google_project.this.billing_account
  display_name    = "dittoSPACE ${var.project}" # budgets of all projects share one list
  budget_filter {
    projects = ["projects/${data.google_project.this.number}"]
  }
  amount {
    specified_amount {
      units = tostring(floor(var.monthly_budget))
    }
  }
  dynamic "threshold_rules" {
    for_each = [0.5, 0.9, 1.0]
    content {
      threshold_percent = threshold_rules.value
    }
  }
}
