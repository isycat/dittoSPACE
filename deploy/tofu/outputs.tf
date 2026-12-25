output "step_1_turn_on_google_sign_in" {
  value       = "https://console.firebase.google.com/project/${var.project}/authentication/providers"
  description = "Click Google, turn it on, choose a support e-mail and save."
}

output "step_2_connect_github" {
  value       = "${local.url}/github/setup"
  description = "Sign in and follow the page."
}
