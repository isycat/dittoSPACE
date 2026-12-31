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

variable "main_url" {
  type        = string
  default     = ""
  description = "Only when people use another address than programs, such as https://example.com/space: pages at public_url then lead there. First do \"A second address\" in deploy/OPTIONS.md. Empty: public_url is for both."
  validation {
    condition     = var.main_url == "" || (var.public_url != "" && can(regex("^https://[a-z0-9-]+(\\.[a-z0-9-]+)+(/space)?/?$", var.main_url)))
    error_message = "Write https://example.com or https://example.com/space, and set public_url too."
  }
}

variable "sign_in_domains" {
  type        = list(string)
  default     = []
  description = "Your own addresses that sign people in themselves, such as [\"dittospace.example.com\"]. First do \"Sign in on your own address\" in deploy/OPTIONS.md. Empty: Google shows <project>.firebaseapp.com."
  validation {
    condition     = alltrue([for d in var.sign_in_domains : can(regex("^[a-z0-9-]+(\\.[a-z0-9-]+)+$", d))])
    error_message = "Write plain domains, without https:// and without a path."
  }
}

variable "feedback_sites" {
  type        = list(string)
  default     = []
  description = "More domains whose web apps can send feedback here, each with everything under it, such as [\"example.com\"]. The addresses dittoSPACE runs on count already."
  validation {
    condition     = alltrue([for d in var.feedback_sites : can(regex("^[a-z0-9-]+(\\.[a-z0-9-]+)+$", d))])
    error_message = "Write plain domains, without https:// and without a path."
  }
}

variable "trusted_proxies" {
  type        = list(string)
  default     = []
  description = "Networks in front of the server and the header each one names the visitor in, such as [\"203.0.113.0/24=X-Client-Address\"]. First read \"Limits behind a proxy\" in deploy/OPTIONS.md."
  validation {
    condition     = alltrue([for p in var.trusted_proxies : can(cidrhost(split("=", p)[0], 0)) && can(regex("^[^=]+=[A-Za-z0-9-]+$", p))])
    error_message = "Write each as range=header, such as 203.0.113.0/24=X-Client-Address."
  }
}

variable "hosting_site" {
  type        = string
  default     = ""
  description = "Makes a Firebase Hosting site with this name, for the website on your own domain (public_url). The name must be free across all of Firebase. See \"Your own domain\" in deploy/OPTIONS.md. Empty: none."
}

variable "preview" {
  type = object({
    site   = string
    domain = string
  })
  default     = null
  description = "Makes a second Hosting site for the newest website from main, on this domain. See \"A preview of main\" in deploy/OPTIONS.md."
  validation {
    condition     = var.preview == null || var.hosting_site != ""
    error_message = "The preview needs hosting_site too."
  }
}

variable "deploy_repository_id" {
  type        = number
  default     = 0
  description = "Lets GitHub Actions of this repository deploy: the \"id\" at https://api.github.com/repos/<owner>/<name>. Turn it on only once the server runs. See \"Deploy from GitHub with a tag\" in deploy/OPTIONS.md. 0: off."
  validation {
    condition     = var.deploy_repository_id == 0 || var.hosting_site != ""
    error_message = "Deploying from GitHub also publishes the website, so it needs hosting_site too."
  }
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
