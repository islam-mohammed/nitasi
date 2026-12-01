package sa.nitasi.core.organisation.internal

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import sa.nitasi.core.organisation.Code
import sa.nitasi.core.organisation.Department
import sa.nitasi.core.organisation.DepartmentId
import sa.nitasi.core.organisation.DepartmentKind
import sa.nitasi.core.organisation.Facility
import sa.nitasi.core.organisation.FacilityId
import sa.nitasi.core.organisation.Names
import sa.nitasi.core.organisation.NewDepartment
import sa.nitasi.core.organisation.NewFacility
import sa.nitasi.core.organisation.OrganisationChangeRefused
import sa.nitasi.core.organisation.OrganisationChangeRefused.Reason
import sa.nitasi.core.organisation.OrganisationChanges
import sa.nitasi.core.organisation.OrganisationDirectory
import sa.nitasi.core.organisation.OrganisationEvents
import sa.nitasi.core.organisation.TimeZones
import sa.nitasi.core.tenancy.CurrentTenant
import java.sql.ResultSet
import java.time.ZoneId
import java.util.UUID

/**
 * Facilities and departments in the tenant's own database, through the core's routing
 * (docs/tenancy.md). Every statement names the bound tenant, so that it is narrowed by equality
 * before the policy checks it again.
 *
 * Every method runs in a transaction, joining the caller's if there is one: a change and its
 * event commit together or not at all. A change to a facility's departments first locks the
 * facility's row, so two changes to one facility's departments take turns and the rules between
 * a department, its parent and its facility cannot be broken by two requests at once. The lock
 * is `for no key update`, which does not hold up other modules' records that refer to the
 * facility.
 */
@Service
@Transactional
internal class JdbcOrganisation(private val jdbc: JdbcClient) : OrganisationDirectory, OrganisationChanges {

    private fun tenant(): UUID = CurrentTenant.get().value

    // ---- Lookup ----

    override fun facility(id: FacilityId): Facility? =
        jdbc.sql("select $FACILITY_COLUMNS from facility where tenant_id = :tenant and id = :id")
            .param("tenant", tenant()).param("id", id.value)
            .query { row, _ -> facilityFrom(row) }.optional().orElse(null)

    override fun facility(code: Code): Facility? =
        jdbc.sql("select $FACILITY_COLUMNS from facility where tenant_id = :tenant and code = :code")
            .param("tenant", tenant()).param("code", code.value)
            .query { row, _ -> facilityFrom(row) }.optional().orElse(null)

    override fun facilities(): List<Facility> =
        jdbc.sql("select $FACILITY_COLUMNS from facility where tenant_id = :tenant order by code")
            .param("tenant", tenant())
            .query { row, _ -> facilityFrom(row) }.list()

    override fun department(id: DepartmentId): Department? =
        jdbc.sql("select $DEPARTMENT_COLUMNS from department where tenant_id = :tenant and id = :id")
            .param("tenant", tenant()).param("id", id.value)
            .query { row, _ -> departmentFrom(row) }.optional().orElse(null)

    override fun departments(facility: FacilityId): List<Department> =
        jdbc.sql("select $DEPARTMENT_COLUMNS from department where tenant_id = :tenant and facility_id = :facility order by code")
            .param("tenant", tenant()).param("facility", facility.value)
            .query { row, _ -> departmentFrom(row) }.list()

    // ---- Facilities ----

    override fun addFacility(facility: NewFacility): Facility {
        val id = jdbc.sql(
            """
            insert into facility (tenant_id, code, name_ar, name_en, time_zone)
            values (:tenant, :code, :ar, :en, :zone)
            on conflict (tenant_id, code) do nothing
            returning id
            """.trimIndent(),
        )
            .param("tenant", tenant()).param("code", facility.code.value)
            .param("ar", facility.names.arabic).param("en", facility.names.english)
            .param("zone", facility.timeZone.id)
            .query(UUID::class.java).optional().orElse(null)
            ?: throw OrganisationChangeRefused(Reason.CODE_TAKEN, "The tenant already has a facility with the code ${facility.code}")
        return recordFacility(FacilityId(id), OrganisationEvents.FACILITY_ADDED)
    }

    override fun changeFacility(id: FacilityId, names: Names, timeZone: ZoneId): Facility {
        TimeZones.requireRegion(timeZone)
        val now = lockedFacility(id)
        if (now.names == names && now.timeZone == timeZone) return now
        jdbc.sql("update facility set name_ar = :ar, name_en = :en, time_zone = :zone where tenant_id = :tenant and id = :id")
            .param("ar", names.arabic).param("en", names.english).param("zone", timeZone.id)
            .param("tenant", tenant()).param("id", id.value)
            .update()
        return recordFacility(id, OrganisationEvents.FACILITY_CHANGED)
    }

    override fun switchOffFacility(id: FacilityId): Facility {
        val now = lockedFacility(id)
        if (!now.active) return now
        val activeDepartments = jdbc.sql("select count(*) from department where tenant_id = :tenant and facility_id = :facility and active")
            .param("tenant", tenant()).param("facility", id.value)
            .query(Long::class.javaObjectType).single()
        if (activeDepartments > 0) {
            throw OrganisationChangeRefused(
                Reason.HAS_ACTIVE_DEPARTMENTS,
                "Facility ${now.code} still has $activeDepartments department(s) switched on. Switch them off first",
            )
        }
        setFacilityActive(id, false)
        return recordFacility(id, OrganisationEvents.FACILITY_SWITCHED_OFF)
    }

    override fun switchOnFacility(id: FacilityId): Facility {
        val now = lockedFacility(id)
        if (now.active) return now
        setFacilityActive(id, true)
        return recordFacility(id, OrganisationEvents.FACILITY_SWITCHED_ON)
    }

    // ---- Departments ----

    override fun addDepartment(department: NewDepartment): Department {
        val facility = lockedFacility(department.facility)
        if (!facility.active) {
            throw OrganisationChangeRefused(Reason.FACILITY_SWITCHED_OFF, "Facility ${facility.code} is switched off")
        }
        department.parent?.let { parentId ->
            val parent = department(parentId)?.takeIf { it.facility == department.facility }
                ?: throw OrganisationChangeRefused(Reason.NOT_FOUND, "Facility ${facility.code} has no department with the ID ${parentId.value}")
            if (!parent.active) {
                throw OrganisationChangeRefused(Reason.PARENT_SWITCHED_OFF, "Department ${parent.code} is switched off")
            }
        }
        val id = jdbc.sql(
            """
            insert into department (tenant_id, facility_id, parent_id, code, name_ar, name_en, kind)
            values (:tenant, :facility, cast(:parent as uuid), :code, :ar, :en, :kind)
            on conflict (tenant_id, facility_id, code) do nothing
            returning id
            """.trimIndent(),
        )
            .param("tenant", tenant()).param("facility", department.facility.value).param("parent", department.parent?.value)
            .param("code", department.code.value).param("ar", department.names.arabic).param("en", department.names.english)
            .param("kind", department.kind.stored)
            .query(UUID::class.java).optional().orElse(null)
            ?: throw OrganisationChangeRefused(Reason.CODE_TAKEN, "Facility ${facility.code} already has a department with the code ${department.code}")
        return recordDepartment(DepartmentId(id), OrganisationEvents.DEPARTMENT_ADDED)
    }

    override fun renameDepartment(id: DepartmentId, names: Names): Department {
        val now = lockedDepartment(id)
        if (now.names == names) return now
        jdbc.sql("update department set name_ar = :ar, name_en = :en where tenant_id = :tenant and id = :id")
            .param("ar", names.arabic).param("en", names.english)
            .param("tenant", tenant()).param("id", id.value)
            .update()
        return recordDepartment(id, OrganisationEvents.DEPARTMENT_RENAMED)
    }

    override fun switchOffDepartment(id: DepartmentId): Department {
        val now = lockedDepartment(id)
        if (!now.active) return now
        val activeBelow = jdbc.sql(
            "select count(*) from department where tenant_id = :tenant and facility_id = :facility and parent_id = :id and active",
        )
            .param("tenant", tenant()).param("facility", now.facility.value).param("id", id.value)
            .query(Long::class.javaObjectType).single()
        if (activeBelow > 0) {
            throw OrganisationChangeRefused(
                Reason.HAS_ACTIVE_DEPARTMENTS,
                "Department ${now.code} still has $activeBelow department(s) under it switched on. Switch them off first",
            )
        }
        setDepartmentActive(id, false)
        return recordDepartment(id, OrganisationEvents.DEPARTMENT_SWITCHED_OFF)
    }

    override fun switchOnDepartment(id: DepartmentId): Department {
        val now = lockedDepartment(id)
        if (now.active) return now
        val facility = facility(now.facility)!!
        if (!facility.active) {
            throw OrganisationChangeRefused(Reason.FACILITY_SWITCHED_OFF, "Facility ${facility.code} is switched off")
        }
        now.parent?.let { parentId ->
            val parent = department(parentId)!!
            if (!parent.active) {
                throw OrganisationChangeRefused(Reason.PARENT_SWITCHED_OFF, "Department ${parent.code} is switched off")
            }
        }
        setDepartmentActive(id, true)
        return recordDepartment(id, OrganisationEvents.DEPARTMENT_SWITCHED_ON)
    }

    // ---- Locks, writes and events ----

    /** The facility, its row locked until the transaction ends. */
    private fun lockedFacility(id: FacilityId): Facility =
        jdbc.sql("select $FACILITY_COLUMNS from facility where tenant_id = :tenant and id = :id for no key update")
            .param("tenant", tenant()).param("id", id.value)
            .query { row, _ -> facilityFrom(row) }.optional().orElse(null)
            ?: throw OrganisationChangeRefused(Reason.NOT_FOUND, "The tenant has no facility with the ID ${id.value}")

    /** The department, read after its facility's row is locked. A department never moves to another facility. */
    private fun lockedDepartment(id: DepartmentId): Department {
        val notFound = { OrganisationChangeRefused(Reason.NOT_FOUND, "The tenant has no department with the ID ${id.value}") }
        val facility = department(id)?.facility ?: throw notFound()
        lockedFacility(facility)
        return department(id) ?: throw notFound()
    }

    private fun setFacilityActive(id: FacilityId, active: Boolean) {
        jdbc.sql("update facility set active = :active where tenant_id = :tenant and id = :id")
            .param("active", active).param("tenant", tenant()).param("id", id.value)
            .update()
    }

    private fun setDepartmentActive(id: DepartmentId, active: Boolean) {
        jdbc.sql("update department set active = :active where tenant_id = :tenant and id = :id")
            .param("active", active).param("tenant", tenant()).param("id", id.value)
            .update()
    }

    /** Writes the event, with the facility as it now stands, and returns that facility. */
    private fun recordFacility(id: FacilityId, eventType: String): Facility {
        record(
            """
            insert into outbox_event (tenant_id, aggregate_type, aggregate_id, event_type, payload)
            select tenant_id, :aggregate, id::text, :type, jsonb_build_object(
                'schemaVersion', 1, 'facilityId', id, 'code', code, 'nameAr', name_ar, 'nameEn', name_en,
                'timeZone', time_zone, 'active', active)
            from facility where tenant_id = :tenant and id = :id
            """.trimIndent(),
            OrganisationEvents.FACILITY, eventType, id.value,
        )
        return facility(id)!!
    }

    /** Writes the event, with the department as it now stands, and returns that department. */
    private fun recordDepartment(id: DepartmentId, eventType: String): Department {
        record(
            """
            insert into outbox_event (tenant_id, aggregate_type, aggregate_id, event_type, payload)
            select tenant_id, :aggregate, id::text, :type, jsonb_build_object(
                'schemaVersion', 1, 'departmentId', id, 'facilityId', facility_id, 'parentId', parent_id, 'code', code,
                'nameAr', name_ar, 'nameEn', name_en, 'kind', kind, 'active', active)
            from department where tenant_id = :tenant and id = :id
            """.trimIndent(),
            OrganisationEvents.DEPARTMENT, eventType, id.value,
        )
        return department(id)!!
    }

    private fun record(sql: String, aggregate: String, eventType: String, id: UUID) {
        val written = jdbc.sql(sql)
            .param("aggregate", aggregate).param("type", eventType).param("tenant", tenant()).param("id", id)
            .update()
        check(written == 1) { "The $eventType event for $id was not written" }
    }

    private companion object {
        const val FACILITY_COLUMNS = "id, code, name_ar, name_en, time_zone, active"
        const val DEPARTMENT_COLUMNS = "id, facility_id, parent_id, code, name_ar, name_en, kind, active"

        fun facilityFrom(row: ResultSet) = Facility(
            id = FacilityId(row.getObject("id", UUID::class.java)),
            code = Code.of(row.getString("code")),
            names = Names(row.getString("name_ar"), row.getString("name_en")),
            timeZone = ZoneId.of(row.getString("time_zone")),
            active = row.getBoolean("active"),
        )

        fun departmentFrom(row: ResultSet) = Department(
            id = DepartmentId(row.getObject("id", UUID::class.java)),
            facility = FacilityId(row.getObject("facility_id", UUID::class.java)),
            parent = row.getObject("parent_id", UUID::class.java)?.let(::DepartmentId),
            code = Code.of(row.getString("code")),
            names = Names(row.getString("name_ar"), row.getString("name_en")),
            kind = DepartmentKind.fromStored(row.getString("kind")),
            active = row.getBoolean("active"),
        )
    }
}
