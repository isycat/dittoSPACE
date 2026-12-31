# Checks the files without a Google account:  tofu init && tofu test

mock_provider "google" {
  mock_data "google_project" {
    defaults = {
      number          = "123456789"
      billing_account = "AAAAAA-BBBBBB-CCCCCC"
    }
  }
  mock_resource "google_service_account" {
    defaults = {
      name   = "projects/my-gcp-project/serviceAccounts/dittospace-run@my-gcp-project.iam.gserviceaccount.com"
      email  = "dittospace-run@my-gcp-project.iam.gserviceaccount.com"
      member = "serviceAccount:dittospace-run@my-gcp-project.iam.gserviceaccount.com"
    }
  }
  mock_resource "google_artifact_registry_repository" {
    defaults = { registry_uri = "europe-west1-docker.pkg.dev/my-gcp-project/dittospace-ghcr" }
  }
  mock_data "google_cloud_run_v2_service" {
    defaults = {
      # A mock must name every field.
      template = [{
        annotations = null
        containers = [{
          args             = null
          base_image_uri   = null
          build_info       = null
          command          = null
          depends_on       = null
          env              = null
          image            = "europe-west1-docker.pkg.dev/my-gcp-project/dittospace/dittospace@sha256:abc"
          liveness_probe   = null
          name             = null
          ports            = null
          readiness_probe  = null
          resources        = null
          sandbox_launcher = null
          startup_probe    = null
          volume_mounts    = null
          working_dir      = null
        }]
        encryption_key                   = null
        execution_environment            = null
        gpu_zonal_redundancy_disabled    = null
        health_check_disabled            = null
        labels                           = { dittospace-commit = "abc" }
        max_instance_request_concurrency = null
        node_selector                    = null
        revision                         = null
        sandboxes                        = null
        scaling                          = null
        service_account                  = null
        session_affinity                 = null
        timeout                          = null
        volumes                          = null
        vpc_access                       = null
        workload_identity_config         = null
      }]
    }
  }
}

mock_provider "google-beta" {}

mock_provider "restapi" {}

variables {
  project   = "my-gcp-project"
  region    = "europe-west1"
  image     = "ghcr.io/example/dittospace:1.0.0"
  data_repo = "my-github-user/dittospace-data"
  owner     = { handle = "alex", name = "Alex", google = "alex@example.com" }
}

run "defaults" {
  command = apply

  assert {
    condition     = output.connect_github == "https://dittospace-123456789.europe-west1.run.app/github/setup"
    error_message = "wrong address: ${output.connect_github}"
  }
  assert {
    condition     = google_cloud_run_v2_service.server.template[0].containers[0].image == "europe-west1-docker.pkg.dev/my-gcp-project/dittospace-ghcr/example/dittospace:1.0.0"
    error_message = "wrong image"
  }
  assert {
    condition = {
      for e in google_cloud_run_v2_service.server.template[0].containers[0].env : e.name => e.value
      if contains(["DS_BOARD", "DS_BOARD_NAME", "DS_AI_ENABLED", "DS_SEARCH_ENGINES", "DS_WAKE_SECRET", "DS_OWNER_ID"], e.name)
    } == { DS_AI_ENABLED = "false", DS_SEARCH_ENGINES = "false", DS_OWNER_ID = "alex" }
    error_message = "wrong settings"
  }
  assert {
    condition     = google_firestore_database.chat.delete_protection_state == "DELETE_PROTECTION_ENABLED" && !google_storage_bucket.files.force_destroy
    error_message = "data must be protected"
  }
  assert {
    condition     = google_project_iam_member.server["firestore"].condition[0].expression == "resource.name == \"projects/my-gcp-project/databases/dittospace\""
    error_message = "the server may use only its own database"
  }
  assert {
    condition     = length(google_artifact_registry_repository.ghcr[0].cleanup_policies) == 2 && !google_artifact_registry_repository.ghcr[0].cleanup_policy_dry_run
    error_message = "old images must be cleaned up"
  }
  assert {
    condition = (
      length(google_firebase_hosting_site.site) + length(google_iam_workload_identity_pool.github) + length(google_service_account.github) == 0 &&
      length(setintersection(keys(google_project_service.api), ["firebasehosting.googleapis.com", "sts.googleapis.com"])) == 0
    )
    error_message = "Hosting and deploying from GitHub are off by default"
  }
  assert {
    condition = (
      jsondecode(restapi_object.google_sign_in.data).firebaseAuthInput.googleSigninProviderConfig.customerSupportEmail == "alex@example.com" &&
      jsondecode(restapi_object.google_sign_in.data).firebaseAuthInput.googleSigninProviderConfig.publicDisplayName == "dittoSPACE"
    )
    error_message = "Google sign-in must be turned on with the owner's address and default display name"
  }
}

run "own_address_and_ai" {
  command = apply

  variables {
    public_url = "https://dittospace.example.com/"
    ai_enabled = true
  }

  assert {
    condition     = contains(google_identity_platform_config.this.authorized_domains, "dittospace.example.com") && output.connect_github == "https://dittospace.example.com/github/setup"
    error_message = "own address not used"
  }
  assert {
    condition     = contains(keys(google_secret_manager_secret.server), "dittospace-wake-tokens")
    error_message = "robot tokens need a secret"
  }
}

run "image_in_artifact_registry" {
  command = apply

  variables {
    image = "europe-west1-docker.pkg.dev/my-gcp-project/images/dittospace:1.0.0"
  }

  assert {
    condition     = google_cloud_run_v2_service.server.template[0].containers[0].image == var.image && length(google_artifact_registry_repository.ghcr) == 0
    error_message = "the image must be used as it is"
  }
}

run "own_domain_and_sign_in" {
  command = apply

  variables {
    public_url      = "https://dittospace.example.com"
    hosting_site    = "my-site"
    sign_in_domains = ["dittospace.example.com", "example.com"]
    feedback_sites  = ["example.org"]
    trusted_proxies = ["203.0.113.0/24=X-Client-Address", "2001:db8::/32=X-Client-Address"]
    main_url        = "https://example.com/space/"
  }

  assert {
    condition = { for e in google_cloud_run_v2_service.server.template[0].containers[0].env : e.name => e.value if contains(["DS_PUBLIC_URL", "DS_MAIN_URL"], e.name) } == {
      DS_PUBLIC_URL = "https://dittospace.example.com", DS_MAIN_URL = "https://example.com/space"
    }
    error_message = "programs and people each have their address"
  }

  assert {
    condition = toset(google_identity_platform_config.this.authorized_domains) == toset([
      "my-gcp-project.firebaseapp.com", "my-gcp-project.web.app", "dittospace-123456789.europe-west1.run.app",
      "dittospace.example.com", "example.com", "my-site.web.app",
    ])
    error_message = "wrong sign-in domains"
  }
  assert {
    condition = one([
      for e in google_cloud_run_v2_service.server.template[0].containers[0].env : e.value if e.name == "DS_SIGN_IN_DOMAINS"
    ]) == "dittospace.example.com,example.com"
    error_message = "the server must know the sign-in domains"
  }
  assert {
    condition = one([
      for e in google_cloud_run_v2_service.server.template[0].containers[0].env : e.value if e.name == "DS_FEEDBACK_SITES"
    ]) == "example.org"
    error_message = "the server must know the added feedback sites"
  }
  assert {
    condition     = keys(google_firebase_hosting_site.site) == ["website"] && google_firebase_hosting_custom_domain.site["website"].custom_domain == "dittospace.example.com"
    error_message = "one site on the own domain"
  }
}

run "deploy_from_github" {
  command = apply

  variables {
    public_url           = "https://dittospace.example.com"
    hosting_site         = "my-site"
    preview              = { site = "my-site-preview", domain = "preview.example.com" }
    deploy_repository_id = 42
  }

  assert {
    condition = (
      startswith(google_iam_workload_identity_pool_provider.github["release"].attribute_condition, "assertion.repository_id == '42' && assertion.ref_type == 'tag'") &&
      startswith(google_iam_workload_identity_pool_provider.github["preview"].attribute_condition, "assertion.repository_id == '42' && assertion.ref == 'refs/heads/main'")
    )
    error_message = "only this repository's releases and main may sign in"
  }
  assert {
    condition     = google_cloud_run_v2_service_iam_member.github["preview"].role == "roles/run.viewer" && length(google_service_account_iam_member.act_as_server) == 1
    error_message = "the preview may not deploy the server"
  }
  assert {
    condition = (
      endswith(google_cloud_run_v2_service.server.template[0].containers[0].image, "@sha256:abc") &&
      google_cloud_run_v2_service.server.template[0].labels["dittospace-commit"] == "abc"
    )
    error_message = "tofu apply must keep the released image and its commit"
  }
  assert {
    condition     = length(output.github_secrets) == 4 && contains(google_identity_platform_config.this.authorized_domains, "preview.example.com")
    error_message = "secrets or preview domain missing"
  }
}

run "github_needs_hosting" {
  command         = plan
  expect_failures = [var.deploy_repository_id]
  variables {
    deploy_repository_id = 42
  }
}

run "bad_handle" {
  command         = plan
  expect_failures = [var.owner]
  variables {
    owner = { handle = "Alex Smith", name = "Alex", google = "alex@example.com" }
  }
}
