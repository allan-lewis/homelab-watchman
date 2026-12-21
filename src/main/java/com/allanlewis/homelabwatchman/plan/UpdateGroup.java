package com.allanlewis.homelabwatchman.plan;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Every pending update for one identifier, which becomes exactly one PR.
 * The same image (or provider) can be pinned in more than one file - e.g.
 * docker.io/allanelewis/homelab-metrics in both a NixOS module and the
 * linux tree's Ansible compose template - and the PR branch is derived
 * from the identifier alone, so per-file PRs would collide on one branch
 * (each apply resetting it and keeping only its own file's edit). Grouping
 * gives one PR that edits every lagging file, matching Renovate's own
 * one-PR-per-package behavior.
 *
 * Only files that are actually behind are members - an up-to-date copy of
 * the same identifier contributes nothing to the PR. The group's kind is
 * the strongest member kind: VERSION_BUMP wins over DIGEST_REFRESH, since
 * a file that only needs a digest refresh is already on the latest tag the
 * version bump targets, so both members move to the same tag@digest.
 *
 * Every member must target the identical newText (one PR = one target
 * value, so its title, rejection marker and AI text all stay honest).
 * Members that disagree - e.g. two files on differently-shaped tags - fail
 * validation and are reported as a reconcile failure instead of producing
 * a PR that half-describes itself.
 */
public record UpdateGroup(String identifier, UpdateKind kind, List<ProposedUpdate> members) {

    public UpdateGroup {
        members = List.copyOf(members);
        if (members.isEmpty()) {
            throw new IllegalArgumentException("An UpdateGroup needs at least one member");
        }
    }

    /**
     * Groups by identifier, preserving the order identifiers first appear
     * in. Identical updates (twingate's duplicated container block in one
     * file produces two equal candidates) collapse to one member.
     */
    public static List<UpdateGroup> of(List<ProposedUpdate> updates) {
        Map<String, LinkedHashSet<ProposedUpdate>> byIdentifier = new LinkedHashMap<>();
        for (ProposedUpdate update : updates) {
            byIdentifier.computeIfAbsent(update.candidate().identifier(), k -> new LinkedHashSet<>()).add(update);
        }

        List<UpdateGroup> groups = new ArrayList<>();
        byIdentifier.forEach((identifier, members) -> {
            UpdateKind kind = members.stream().anyMatch(m -> m.kind() == UpdateKind.VERSION_BUMP)
                    ? UpdateKind.VERSION_BUMP
                    : UpdateKind.DIGEST_REFRESH;
            groups.add(new UpdateGroup(identifier, kind, new ArrayList<>(members)));
        });
        return groups;
    }

    /** The member that speaks for the whole group (title, release notes, rejection marker). */
    public ProposedUpdate primary() {
        return members.stream().filter(m -> m.kind() == kind).findFirst().orElseThrow();
    }

    /** Throws if members disagree on the value they'd move to - see the class doc. */
    public void requireSingleTarget() {
        String target = primary().newText();
        List<String> disagreeing = members.stream()
                .filter(m -> !m.newText().equals(target))
                .map(m -> m.file() + " -> " + m.newText())
                .toList();
        if (!disagreeing.isEmpty()) {
            throw new IllegalStateException("Files pinning " + identifier + " disagree on the target value: "
                    + primary().file() + " -> " + target + ", " + String.join(", ", disagreeing));
        }
    }

    /** Distinct files this group edits, in a stable order. */
    public List<Path> files() {
        return members.stream().map(ProposedUpdate::file).distinct().sorted(Comparator.naturalOrder()).toList();
    }

    public List<ProposedUpdate> membersIn(Path file) {
        return members.stream().filter(m -> m.file().equals(file)).toList();
    }
}
