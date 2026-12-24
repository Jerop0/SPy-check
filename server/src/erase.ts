import type { Queryable } from "./db.ts";

/** Has Didit erase the documents of a claim, a whole family's claims, or a person's claims. */
export async function eraseDocuments(q: Queryable, by: "claim" | "family" | "person", id: string) {
  const where = { claim: "c.id = $1", family: "c.family_id = $1", person: "c.claimant_id = $1" }[by];
  await q.query(
    `insert into cleanup_tasks (kind, ref) select 'didit_delete', i.session_id from identity_checks i join claims c on c.id = i.claim_id where ${where}`,
    [id],
  );
}

/** Ends the open claims on a family, or only those of one person in it. */
export async function cancelClaims(q: Queryable, familyId: string, claimantId: string | null = null) {
  const { rows } = await q.query(
    `update claims set status = 'cancelled', decided_at = now()
      where family_id = $1 and ($2::uuid is null or claimant_id = $2) and status in ('identity', 'waiting') returning id`,
    [familyId, claimantId],
  );
  for (const c of rows) await eraseDocuments(q, "claim", c.id);
}
