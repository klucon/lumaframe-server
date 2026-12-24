<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Library selection: "all" or checked ones; [chosen] = there is no "all" option (kids profile). Shared by account access (admin) and profiles (My account). -->
<script>
  let { tx, libraries, chosen = false, access = $bindable({ allLibraries: true, libraryIds: [] }) } = $props()

  function toggle(id, on) {
    const ids = new Set(access.libraryIds)
    if (on) ids.add(id)
    else ids.delete(id)
    access = { ...access, libraryIds: [...ids] }
  }
</script>

<div class="access">
  {#if !chosen}<label class="check"><input type="checkbox" checked={access.allLibraries} onchange={(e) => (access = { ...access, allLibraries: e.currentTarget.checked })} />{tx.profiles.allLocalLibraries}</label>{/if}
  {#if !access.allLibraries}
    <div class="access-list">
      {#each libraries as l}
        <label class="check"><input type="checkbox" checked={access.libraryIds.includes(l.id)} onchange={(e) => toggle(l.id, e.currentTarget.checked)} />{l.name} <span class="badge">{tx.types[l.type]}</span></label>
      {/each}
    </div>
  {/if}
</div>
