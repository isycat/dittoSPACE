# Turns on "Continue with Google". Google's own provider can only do that with an OAuth client made by hand in the
# console, so this makes the call that Google's Firebase CLI makes (firebase deploy --only auth), which also makes the client.

# Ephemeral: the access token is never written to the state file.
ephemeral "google_client_config" "me" {}

provider "restapi" {
  uri = "https://firebase.googleapis.com"
  headers = {
    Authorization       = "Bearer ${ephemeral.google_client_config.me.access_token}"
    Content-Type        = "application/json"
    x-goog-user-project = var.project
  }
}

locals {
  web_app_path = "/v1beta1/projects/${var.project}/webApps/${google_firebase_web_app.web.app_id}"
}

resource "restapi_object" "google_sign_in" {
  object_id     = google_firebase_web_app.web.app_id
  path          = "/v1alpha/firebase:provisionFirebaseApp"
  update_path   = "/v1alpha/firebase:provisionFirebaseApp"
  update_method = "POST"
  # The call has nothing to read back or delete, so those two only look at the web app.
  read_path                 = local.web_app_path
  destroy_path              = local.web_app_path
  destroy_method            = "GET"
  ignore_all_server_changes = true

  data = jsonencode({
    parent       = "projects/${var.project}"
    appNamespace = google_firebase_web_app.web.app_id
    webInput     = {}
    firebaseAuthInput = {
      googleSigninProviderMode = "PROVIDER_ENABLED"
      googleSigninProviderConfig = {
        publicDisplayName    = var.team_name
        customerSupportEmail = var.owner.google
        oauthRedirectUris    = ["https://${var.project}.firebaseapp.com/__/auth/handler"]
      }
    }
  })
  depends_on = [google_identity_platform_config.this]
}
