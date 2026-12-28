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
      email  = "dittospace-run@my-gcp-project.iam.gserviceaccount.com"
      member = "serviceAccount:dittospace-run@my-gcp-project.iam.gserviceaccount.com"
    }
  }
  mock_resource "google_artifact_registry_repository" {
    defaults = { registry_uri = "europe-west1-docker.pkg.dev/my-gcp-project/dittospace-ghcr" }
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

run "bad_handle" {
  command         = plan
  expect_failures = [var.owner]
  variables {
    owner = { handle = "Alex Smith", name = "Alex", google = "alex@example.com" }
  }
}
