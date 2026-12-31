# The website on your own domain, with Firebase Hosting. Only with hosting_site. The website's files are not made here:
# web/deploy/hosting.mjs publishes them.

locals {
  hosting = var.hosting_site != ""
  sites = local.hosting ? merge(
    { website = { site = var.hosting_site, app = google_firebase_web_app.web.app_id, domain = var.public_url != "" ? local.domain : null } },
    # Only one site can be linked to a web app.
    var.preview != null ? { preview = { site = var.preview.site, app = null, domain = var.preview.domain } } : {}
  ) : {}
}

resource "google_firebase_hosting_site" "site" {
  for_each   = local.sites
  provider   = google-beta
  project    = google_firebase_project.this.project
  site_id    = each.value.site
  app_id     = each.value.app
  depends_on = [google_project_service.api]
}

resource "google_firebase_hosting_custom_domain" "site" {
  for_each              = { for k, v in local.sites : k => v.domain if v.domain != null }
  provider              = google-beta
  project               = google_firebase_project.this.project
  site_id               = google_firebase_hosting_site.site[each.key].site_id
  custom_domain         = each.value
  wait_dns_verification = false # the records to create are in the output dns_records
}
