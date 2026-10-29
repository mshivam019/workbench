// OMP's supported provider-registration API changes only this process's credential.
// Omitting models/baseUrl preserves the user's catalog and endpoint overrides.
export default function selectedClaudeAccount(pi) {
  if (process.env.ANTHROPIC_OAUTH_TOKEN?.trim()) {
    pi.registerProvider("anthropic", { apiKey: "ANTHROPIC_OAUTH_TOKEN" });
  }
}
