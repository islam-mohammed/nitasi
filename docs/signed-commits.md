# Signed commits

The repository does not require signed commits yet. This page is what has to happen first, what
the rule is worth, and what it is not worth. The switch itself is one line, recorded in
[.github/rulesets](../.github/rulesets/README.md); everything hard about it is below.

## What a signature proves, and what it does not

A signature proves that whoever created the commit held a particular private key. That is all.

It does **not** prove who wrote the code. `CLAUDE.md` has every commit authored and committed as
the owner, including the ones Claude writes, from the owner's own clone. If that clone signs, then
Claude's commits are signed as the owner too, and a signature cannot tell the two apart. Anyone
reading this repository's history should know that.

What the rule does buy is narrower and still worth having: with it on, nobody can put a commit on
`main` that claims to be the owner without the owner's signing key. Today the author field is a
string anyone can type, so that claim is free. A compromised token, or write access gained some
other way, currently buys the ability to commit as the owner; with signatures required, it does
not.

## Where the repository actually stands

Measured on 29 November 2026, not assumed:

| Commits | Verified? | Why |
| --- | --- | --- |
| Dependabot's (for example the head of #4) | **yes** | GitHub signs them |
| Merge commits made by GitHub's merge button | **yes** | GitHub's `web-flow` key signs them |
| `f85f989`, `996fef3` on `main` | no — `unknown_key` | **SSH-signed with an ed25519 key that is not registered on the account** |
| `f4110c8`, `2e8cec8`, `2a5d6c4` on `main` | no — `unsigned` | no signature at all |
| Every commit on the open Claude branches | no — `unsigned` | no signing configured in this clone |

Two things follow. First, **the rule would not break Dependabot or the merge button**, which is the
usual reason people avoid it. Second, **signing was already half set up**: someone signed two
commits with an SSH key, but GitHub cannot verify them because that public key is not registered as
a *signing* key on the account. An authentication key and a signing key are registered separately,
and adding one does not add the other.

The key is the same in both commits. To see it:

```sh
git log -1 --format=%GG f85f989        # the signature itself
```

Its fingerprint is `SHA256:32dP45eSMmVSt/G/CGvcxl/P+MO3Nwj9xeTh/GSA2wc`. Compare that against
`ssh-keygen -lf <your public key>` to find which key it was, and against the signing keys listed at
**Settings → SSH and GPG keys** to confirm it is missing there.

Nothing in this page commits key material. A public key is not a secret, but `CLAUDE.md` says never
to commit a key, and that is the owner's call to make rather than Claude's. If an
`allowed_signers` file would be useful for local verification, say so and it can be added
deliberately.

## The decision this needs

Enabling the rule means the clone Claude works in has to hold a signing key, because Claude's
commits go to `main` through the same pull requests as everyone's. There are two honest ways to do
that:

1. **The owner's existing key signs everything from that machine.** Simplest, and already the de
   facto situation for `f85f989`. The cost is that one key covers the owner's own work and the
   work Claude writes.
2. **A second key, for that machine only, registered as a signing key on the owner's account.**
   Verifies identically, and can be revoked on its own if the machine is lost, without touching the
   owner's primary key. This is the better default.

Either way the signature says "the owner's account vouches for this commit", which is what the
repository already claims in its author field — the difference is that it becomes true.

## Setting it up

SSH signing, not GPG: it reuses the key format already in use here and needs no keyring.

```sh
# 1. A signing key for this machine (skip if reusing an existing key)
ssh-keygen -t ed25519 -C "nitasi signing, <machine name>" -f ~/.ssh/nitasi_signing

# 2. Register the PUBLIC key on GitHub as a Signing Key - not an Authentication Key
#    Settings -> SSH and GPG keys -> New SSH key -> Key type: Signing Key
cat ~/.ssh/nitasi_signing.pub

# 3. Tell git to use it
git config --global gpg.format ssh
git config --global user.signingkey ~/.ssh/nitasi_signing.pub
git config --global commit.gpgsign true
git config --global tag.gpgsign true

# 4. Prove it works before the rule is on
git commit --allow-empty -m "signing check"
git log -1 --format='%G? %GK'        # expect a signature; GitHub shows "Verified" after a push
```

`gh` needs an extra scope to list the account's signing keys from the terminal, which is why the
check above is done in the browser instead. If you would rather do it from the terminal:
`gh auth refresh -h github.com -s admin:ssh_signing_key`.

## Turning the rule on

**In this order.** The rule rejects an unsigned push the moment it is active, so signing has to work
first or work stops.

1. Set up signing as above, on every machine that commits, Claude's clone included.
2. Push one signed commit on a branch and confirm GitHub shows it as **Verified**.
3. Add `{ "type": "required_signatures" }` to the `rules` array in
   `.github/rulesets/main.json`, and apply it with the `PUT` recorded in
   [.github/rulesets/README.md](../.github/rulesets/README.md).

Step 3 last. Applied before step 1, it blocks every push to `main` including the one that would fix
it, and the only way out is to disable the ruleset.

Two things it will not do. It does not retroactively verify the five unverified commits already on
`main`; history stays as it is. And whether an unsigned commit inside a pull request blocks the
merge depends on the merge method — GitHub signs the commit it creates for a squash or a merge
button press — so do not rely on that as a safety net. Sign the commits and the question does not
arise.
