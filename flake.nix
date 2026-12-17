{
  # Nix dev shell for JFalkorDB: the toolchain the `just` recipes need, so NixOS (or any Nix) users get
  # a working environment with `nix develop` (or automatically via direnv's `.envrc`). It only provides
  # tools; every build/test still runs through the same `just` recipes CI uses. See CONTRIBUTING.md.
  description = "JFalkorDB development shell";

  inputs.nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";

  outputs =
    { self, nixpkgs }:
    let
      systems = [
        "x86_64-linux"
        "aarch64-linux"
        # No x86_64-darwin: nixpkgs 26.11 dropped Intel macOS and refuses to evaluate it.
        "aarch64-darwin"
      ];
      forAllSystems = f: nixpkgs.lib.genAttrs systems (system: f nixpkgs.legacyPackages.${system});
    in
    {
      devShells = forAllSystems (pkgs: {
        default = pkgs.mkShell {
          packages = [
            # Build JDK (keep in step with .sdkmanrc). Also covers `just pin-check` (needs 21-23).
            pkgs.jdk21
            pkgs.just
            # ./mvnw (only-script) falls back to the .tar.gz Maven when `unzip` is missing, which fails
            # the pinned distributionSha256Sum (that's the .zip's), so the wrapper needs it.
            pkgs.unzip
            pkgs.git
            pkgs.gh
            # `falkordb-image`, `bench-compare`, and `just spellcheck` (pyspelling + aspell/en).
            (pkgs.python3.withPackages (ps: [ ps.pyspelling ]))
            (pkgs.aspellWithDicts (d: [ d.en ]))
            # Docker CLI for `db-up` / Testcontainers. The daemon comes from the host
            # (NixOS: `virtualisation.docker.enable = true;`).
            pkgs.docker-client
          ];

          JAVA_HOME = pkgs.jdk21.home;
          # Extra JDKs for the runtime smokes, e.g. `just verify-jdk8 "$JAVA_8_HOME"`.
          JAVA_8_HOME = pkgs.jdk8.home;
          JAVA_11_HOME = pkgs.jdk11.home;
          JAVA_17_HOME = pkgs.jdk17.home;

          # mkShell exports SOURCE_DATE_EPOCH=315532800 (1980-01-01); Maven then stamps archives with
          # it and the javadoc jar fails ("not within the valid range"). CI builds without it, so match.
          shellHook = ''
            unset SOURCE_DATE_EPOCH
          '';
        };
      });

      formatter = forAllSystems (pkgs: pkgs.nixfmt);
    };
}
