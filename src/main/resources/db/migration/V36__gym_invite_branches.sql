-- Hoca daveti birden fazla şube için olabilir: gym_invites.gym_id davetin oluşturulduğu şube, buradakiler ek şubeler.
CREATE TABLE gym_invite_branches (
    invite_id  UUID NOT NULL REFERENCES gym_invites (id) ON DELETE CASCADE,
    gym_id     UUID NOT NULL REFERENCES gyms (id),
    PRIMARY KEY (invite_id, gym_id)
);
