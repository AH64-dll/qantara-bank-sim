package generator

import "fmt"

// GenerateActors produces a deterministic, sorted roster of synthetic actors
// with distinct person-level principal IDs and reproducible branch/book bindings.
func GenerateActors(m *Manifest, runID string) []Actor {
	primaryBook := m.Books[0]
	primaryBranch := m.Branches[0]
	secondaryBranch := m.Branches[0]
	if len(m.Branches) > 1 {
		secondaryBranch = m.Branches[1]
	}

	actors := make([]Actor, 0, m.Actors.Total()+2)

	// System bootstrap actor (allocates opening capital once).
	actors = append(actors, Actor{
		ActorID:     "actor-bootstrap-001",
		PrincipalID: "prn-bootstrap-001",
		Role:        "BOOTSTRAP",
		Branch:      secondaryBranch,
		Book:        primaryBook,
		StreamName:  fmt.Sprintf("%s/actor/actor-bootstrap-001", runID),
		Synthetic:   true,
	})

	// Finance controller actor (seals business day close).
	actors = append(actors, Actor{
		ActorID:     "actor-finance-001",
		PrincipalID: "prn-finance-001",
		Role:        "FINANCE_CONTROLLER",
		Branch:      primaryBranch,
		Book:        primaryBook,
		StreamName:  fmt.Sprintf("%s/actor/actor-finance-001", runID),
		Synthetic:   true,
	})

	// Company payment preparers (distinct principals from signatories).
	for i := 1; i <= m.Actors.Preparers; i++ {
		id := fmt.Sprintf("actor-preparer-%03d", i)
		acct := "company-a"
		if i > 1 {
			acct = fmt.Sprintf("company-%03d", i)
		}
		actors = append(actors, Actor{
			ActorID:     id,
			PrincipalID: fmt.Sprintf("prn-preparer-%03d", i),
			Role:        "PREPARER",
			Branch:      m.Branches[(i-1)%len(m.Branches)],
			Book:        m.Books[(i-1)%len(m.Books)],
			AccountID:   acct,
			StreamName:  fmt.Sprintf("%s/actor/%s", runID, id),
			Synthetic:   true,
		})
	}

	// Authorized signatories (distinct natural persons from preparers for maker-checker separation).
	for i := 1; i <= m.Actors.Signatories; i++ {
		id := fmt.Sprintf("actor-signatory-%03d", i)
		acct := "company-a"
		if i > 1 {
			acct = fmt.Sprintf("company-%03d", i)
		}
		actors = append(actors, Actor{
			ActorID:     id,
			PrincipalID: fmt.Sprintf("prn-signatory-%03d", i),
			Role:        "SIGNATORY",
			Branch:      m.Branches[(i-1)%len(m.Branches)],
			Book:        m.Books[(i-1)%len(m.Books)],
			AccountID:   acct,
			StreamName:  fmt.Sprintf("%s/actor/%s", runID, id),
			Synthetic:   true,
		})
	}

	// Employees (beneficiaries of payroll; first employee assigned to Branch B in two-branch payroll).
	for i := 1; i <= m.Actors.Employees; i++ {
		id := fmt.Sprintf("actor-employee-%03d", i)
		acct := "employee-b"
		br := secondaryBranch
		if i > 1 {
			acct = fmt.Sprintf("employee-%03d", i)
			br = m.Branches[i%len(m.Branches)]
		}
		actors = append(actors, Actor{
			ActorID:     id,
			PrincipalID: fmt.Sprintf("prn-employee-%03d", i),
			Role:        "EMPLOYEE",
			Branch:      br,
			Book:        m.Books[(i-1)%len(m.Books)],
			AccountID:   acct,
			StreamName:  fmt.Sprintf("%s/actor/%s", runID, id),
			Synthetic:   true,
		})
	}

	// Branch tellers (round-robin 1-to-1 across branches so every branch has dedicated teller coverage).
	for i := 1; i <= m.Actors.Tellers; i++ {
		id := fmt.Sprintf("actor-teller-%03d", i)
		br := m.Branches[(i-1)%len(m.Branches)]
		actors = append(actors, Actor{
			ActorID:     id,
			PrincipalID: fmt.Sprintf("prn-teller-%03d", i),
			Role:        "TELLER",
			Branch:      br,
			Book:        m.Books[(i-1)%len(m.Books)],
			AccountID:   fmt.Sprintf("branch-cash-%s", br),
			StreamName:  fmt.Sprintf("%s/actor/%s", runID, id),
			Synthetic:   true,
		})
	}

	// Optional extended roles for scale / governance runs.
	for i := 1; i <= m.Actors.Customers; i++ {
		id := fmt.Sprintf("actor-customer-%06d", i)
		actors = append(actors, Actor{
			ActorID:     id,
			PrincipalID: fmt.Sprintf("prn-customer-%06d", i),
			Role:        "CUSTOMER",
			Branch:      m.Branches[(i-1)%len(m.Branches)],
			Book:        m.Books[(i-1)%len(m.Books)],
			AccountID:   fmt.Sprintf("cust-acct-%06d", i),
			StreamName:  fmt.Sprintf("%s/actor/%s", runID, id),
			Synthetic:   true,
		})
	}
	for i := 1; i <= m.Actors.Companies; i++ {
		id := fmt.Sprintf("actor-company-%05d", i)
		actors = append(actors, Actor{
			ActorID:     id,
			PrincipalID: fmt.Sprintf("prn-company-%05d", i),
			Role:        "COMPANY",
			Branch:      m.Branches[(i-1)%len(m.Branches)],
			Book:        m.Books[(i-1)%len(m.Books)],
			AccountID:   fmt.Sprintf("corp-acct-%05d", i),
			StreamName:  fmt.Sprintf("%s/actor/%s", runID, id),
			Synthetic:   true,
		})
	}
	for i := 1; i <= m.Actors.ExternalAuditors; i++ {
		id := fmt.Sprintf("actor-auditor-%03d", i)
		actors = append(actors, Actor{
			ActorID:     id,
			PrincipalID: fmt.Sprintf("prn-auditor-%03d", i),
			Role:        "EXTERNAL_AUDITOR",
			Branch:      primaryBranch,
			Book:        primaryBook,
			StreamName:  fmt.Sprintf("%s/actor/%s", runID, id),
			Synthetic:   true,
		})
	}

	return actors
}

func findActorByRoleAndBranch(actors []Actor, role, branch string) (Actor, bool) {
	for _, a := range actors {
		if a.Role == role && (branch == "" || a.Branch == branch) {
			return a, true
		}
	}
	return Actor{}, false
}
