terraform {
  required_version = ">= 1.11" # ephemeral resources
  required_providers {
    google = {
      source  = "hashicorp/google"
      version = "~> 8.12"
    }
    google-beta = {
      source  = "hashicorp/google-beta" # Firebase resources
      version = "~> 8.12"
    }
    restapi = {
      source  = "Mastercard/restapi" # turns on Google sign-in, see signin.tf
      version = "3.0.1"
    }
  }
}

# Uses your own Google sign-in. In Cloud Shell there is nothing to set up. Elsewhere:
#   export GOOGLE_OAUTH_ACCESS_TOKEN=$(gcloud auth print-access-token)
provider "google" {
  project               = var.project
  region                = var.region
  billing_project       = var.project
  user_project_override = true
}

provider "google-beta" {
  project               = var.project
  region                = var.region
  billing_project       = var.project
  user_project_override = true
}
