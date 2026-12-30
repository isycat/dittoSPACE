variable "project" {
  type        = string
  description = "Id of a Google Cloud project with billing turned on. A new one is best."
}

variable "region" {
  type        = string
  description = "Where everything runs, such as europe-west1 or us-central1."
}

variable "image" {
  type        = string
  description = "The server's image: a public one on GitHub's registry, such as ghcr.io/example/dittospace:1.0.0, or one in an Artifact Registry that this project can read."
  validation {
    condition     = startswith(var.image, "ghcr.io/") || can(regex("^[a-z0-9-]+-docker\\.pkg\\.dev/", var.image))
    error_message = "The image must start with ghcr.io/ or <region>-docker.pkg.dev/."
  }
}

variable "team_name" {
  type        = string
  default     = "dittoSPACE"
  description = "Name shown on the Google sign-in screen."
}

variable "owner" {
  type = object({
    handle = string
    name   = string
    google = string
  })
  description = "You: your @handle in chat, your name, and the Google account you will sign in to dittoSPACE with."
  validation {
    condition     = can(regex("^[a-z0-9][a-z0-9-]{0,38}$", var.owner.handle))
    error_message = "The handle can hold lowercase letters, digits and dashes."
  }
}

variable "data_repo" {
  type        = string
  description = "The private GitHub repository for your team's tasks and wiki, as owner/name."
  validation {
    condition     = can(regex("^[A-Za-z0-9-]+/[A-Za-z0-9._-]+$", var.data_repo))
    error_message = "Write it as owner/name."
  }
}

variable "monthly_budget" {
  type        = number
  default     = 10
  description = "Google e-mails you when the project gets near this amount, in your billing account's currency. It only warns. 0: no budget."
}

variable "ai_enabled" {
  type        = bool
  default     = false
  description = "The AI module: robots, MCP and wakes."
}

variable "search_engines" {
  type        = bool
  default     = false
  description = "true lets search engines list the site."
}

variable "privacy_contact" {
  type        = string
  default     = ""
  description = "Who runs this site and how to reach them, such as \"Example Ltd (privacy@example.com)\". Everybody can read it at /privacy, without signing in. The sign-in page links there once this is set."
}

variable "github_sign_in" {
  type        = bool
  default     = false
  description = "Show the GitHub sign-in button too. Turn GitHub on in Firebase Authentication first."
}

variable "public_url" {
  type        = string
  default     = ""
  description = "Your own address, such as https://dittospace.example.com. Empty: the address Google gives the server."
}

variable "extra_settings" {
  type        = map(string)
  default     = {}
  description = "Any other DS_ setting of the server. Don't put secrets here."
}

variable "allow_delete" {
  type        = bool
  default     = false
  description = "Safety catch: chat and pictures can only be deleted while this is true."
}
