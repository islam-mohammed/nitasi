package sa.nitasi.core.organisation

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import sa.nitasi.core.organisation.OrganisationChangeRefused.Reason
import sa.nitasi.core.organisation.internal.JdbcOrganisation
import sa.nitasi.core.tenancy.NoTenantBound
import sa.nitasi.core.tenancy.TenantBinder
import sa.nitasi.core.tenancy.TenantId
import sa.nitasi.core.tenancy.routing.ScratchCell
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The organisation module against a scratch cell built by the real migrations: two synthetic
 * clinics in a shared database and a synthetic hospital in a dedicated one. The module reaches
 * them as module code does, through the routing, as the core's own logins.
 *
 * The module's methods are transactional in the application; here each call is wrapped in a
 * transaction of the routing, which is what Spring does for it.
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
internal class OrganisationIT {

    private val cell = ScratchCell("organisation")
    private lateinit var routing: ScratchCell.Routing
    private lateinit var organisation: JdbcOrganisation

    private val clinicA get() = cell.clinicA
    private val clinicB get() = cell.clinicB
    private val hospital get() = cell.hospital

    private val riyadh = ZoneId.of("Asia/Riyadh")
    private val sequence = AtomicInteger()

    @BeforeAll
    fun start() {
        cell.create()
        routing = cell.routing()
        assertThat(routing.refresh()).isTrue()
        organisation = JdbcOrganisation(JdbcClient.create(routing.dataSource))
    }

    @AfterAll
    fun stop() {
        routing.close()
        cell.remove()
    }

    /** Runs [work] as one transaction of [tenant]'s work. */
    private fun <T> asTenant(tenant: TenantId, work: () -> T): T =
        TenantBinder.bind(tenant) { routing.transactions.execute { work() } } as T

    private fun refusal(work: () -> Unit): OrganisationChangeRefused {
        val failure = runCatching(work).exceptionOrNull() ?: throw AssertionError("The change was not refused")
        return failure as? OrganisationChangeRefused ?: throw AssertionError("Refused, but not by the module", failure)
    }

    private fun uniqueCode(prefix: String) = Code.of("$prefix-${sequence.incrementAndGet()}")

    private fun newFacility(tenant: TenantId, code: Code = uniqueCode("F")) = asTenant(tenant) {
        organisation.addFacility(NewFacility(code, Names("منشأة تجريبية", "Synthetic Facility"), riyadh))
    }

    private fun newDepartment(
        tenant: TenantId,
        facility: FacilityId,
        parent: DepartmentId? = null,
        code: Code = uniqueCode("D"),
        kind: DepartmentKind = DepartmentKind.WARD,
    ) = asTenant(tenant) {
        organisation.addDepartment(NewDepartment(facility, code, Names("قسم تجريبي", "Synthetic Department"), kind, parent))
    }

    private data class Event(val tenant: UUID, val aggregate: String, val type: String, val payload: String)

    /** The events about one record, oldest first, as [tenant] sees them. */
    private fun eventsAbout(tenant: TenantId, id: UUID): List<Event> = asTenant(tenant) {
        routing.jdbc.query(
            "select tenant_id, aggregate_type, event_type, payload::text from outbox_event where tenant_id = ? and aggregate_id = ? order by id",
            { row, _ -> Event(row.getObject(1, UUID::class.java), row.getString(2), row.getString(3), row.getString(4)) },
            tenant.value, id.toString(),
        )
    }

    // ---- Each tenant sees its own ----

    @Test
    fun `a facility is seen by its own tenant only, in a shared database as in a dedicated one`() {
        val code = uniqueCode("MAIN")
        val ofA = newFacility(clinicA, code)
        val ofHospital = newFacility(hospital, code)

        asTenant(clinicA) {
            assertThat(organisation.facility(ofA.id)).isEqualTo(ofA)
            assertThat(organisation.facility(code)).isEqualTo(ofA)
            assertThat(organisation.facility(ofHospital.id)).isNull()
        }
        asTenant(clinicB) {
            assertThat(organisation.facility(ofA.id)).describedAs("clinic B, same database").isNull()
            assertThat(organisation.facility(code)).isNull()
            assertThat(organisation.facilities().map { it.id }).doesNotContain(ofA.id, ofHospital.id)
        }
        asTenant(hospital) { assertThat(organisation.facility(code)).isEqualTo(ofHospital) }
    }

    @Test
    fun `a tenant cannot add a department to another tenant's facility, nor reach its departments`() {
        val ofA = newFacility(clinicA)
        val ward = newDepartment(clinicA, ofA.id)

        assertThat(refusal { newDepartment(clinicB, ofA.id) }.reason).isEqualTo(Reason.NOT_FOUND)
        asTenant(clinicB) {
            assertThat(organisation.department(ward.id)).isNull()
            assertThat(organisation.departments(ofA.id)).isEmpty()
        }
        assertThat(refusal { asTenant(clinicB) { organisation.switchOffDepartment(ward.id) } }.reason).isEqualTo(Reason.NOT_FOUND)
        assertThat(refusal { asTenant(clinicB) { organisation.switchOffFacility(ofA.id) } }.reason).isEqualTo(Reason.NOT_FOUND)

        // Past the module, straight to the table as the core's login: the key to the facility refuses.
        assertThatThrownBy {
            asTenant(clinicB) {
                routing.jdbc.update(
                    "insert into department (tenant_id, facility_id, code, name_ar, name_en, kind) values (?, ?, 'X', 'س', 'X', 'ward')",
                    clinicB.value, ofA.id.value,
                )
            }
        }.isInstanceOf(DataAccessException::class.java).hasMessageContaining("department_tenant_id_facility_id_fkey")
    }

    @Test
    fun `nothing is read or changed with no tenant bound`() {
        listOf<() -> Any?>(
            { organisation.facilities() },
            { organisation.addFacility(NewFacility(uniqueCode("F"), Names("أ", "A"), riyadh)) },
        ).forEach { work ->
            val failure = runCatching { routing.transactions.execute { work() } }.exceptionOrNull()
            assertThat(generateSequence(failure) { it.cause }.any { it is NoTenantBound }).describedAs("refused for want of a tenant: %s", failure).isTrue()
        }
    }

    // ---- Codes ----

    @Test
    fun `a code is used once in a tenant for a facility, and once in a facility for a department`() {
        val code = uniqueCode("DUP")
        val first = newFacility(clinicA, code)
        assertThat(refusal { newFacility(clinicA, code) }.reason).isEqualTo(Reason.CODE_TAKEN)
        // Another tenant in the same database may use it.
        newFacility(clinicB, code)

        val second = newFacility(clinicA)
        val departmentCode = uniqueCode("ER")
        newDepartment(clinicA, first.id, code = departmentCode)
        assertThat(refusal { newDepartment(clinicA, first.id, code = departmentCode) }.reason).isEqualTo(Reason.CODE_TAKEN)
        newDepartment(clinicA, second.id, code = departmentCode)

        asTenant(clinicA) { assertThat(organisation.facilities().count { it.code == code }).isEqualTo(1) }
    }

    // ---- Events ----

    @Test
    fun `each change writes one event, in its tenant, with the record as it now stands`() {
        val facility = newFacility(clinicA)
        val ward = newDepartment(clinicA, facility.id, kind = DepartmentKind.WARD)
        val bay = newDepartment(clinicA, facility.id, parent = ward.id, kind = DepartmentKind.WARD)

        asTenant(clinicA) {
            organisation.changeFacility(facility.id, Names("المنشأة الجديدة", "The New Facility"), ZoneId.of("Asia/Dubai"))
            organisation.renameDepartment(bay.id, Names("الجناح ب", "Bay B"))
            organisation.switchOffDepartment(bay.id)
            organisation.switchOnDepartment(bay.id)
            organisation.switchOffDepartment(bay.id)
            organisation.switchOffDepartment(ward.id)
            organisation.switchOffFacility(facility.id)
            organisation.switchOnFacility(facility.id)
        }

        val facilityEvents = eventsAbout(clinicA, facility.id.value)
        assertThat(facilityEvents.map { it.type }).containsExactly("FacilityAdded", "FacilityChanged", "FacilitySwitchedOff", "FacilitySwitchedOn")
        assertThat(facilityEvents).allSatisfy {
            assertThat(it.tenant).isEqualTo(clinicA.value)
            assertThat(it.aggregate).isEqualTo("Facility")
        }
        assertThat(facilityEvents[1].payload)
            .contains("\"schemaVersion\": 1", "\"facilityId\": \"${facility.id.value}\"", "\"code\": \"${facility.code}\"")
            .contains("\"nameAr\": \"المنشأة الجديدة\"", "\"nameEn\": \"The New Facility\"", "\"timeZone\": \"Asia/Dubai\"", "\"active\": true")
        assertThat(facilityEvents[2].payload).contains("\"active\": false")

        assertThat(eventsAbout(clinicA, bay.id.value).map { it.type })
            .containsExactly("DepartmentAdded", "DepartmentRenamed", "DepartmentSwitchedOff", "DepartmentSwitchedOn", "DepartmentSwitchedOff")
        assertThat(eventsAbout(clinicA, bay.id.value).first().payload)
            .contains("\"departmentId\": \"${bay.id.value}\"", "\"facilityId\": \"${facility.id.value}\"", "\"parentId\": \"${ward.id.value}\"")
            .contains("\"kind\": \"ward\"", "\"schemaVersion\": 1")
        assertThat(eventsAbout(clinicA, ward.id.value).first().payload).contains("\"parentId\": null")
        assertThat(eventsAbout(clinicA, ward.id.value).map { it.aggregate }.distinct()).containsExactly("Department")

        // Another tenant in the same database sees none of them.
        assertThat(eventsAbout(clinicB, facility.id.value)).isEmpty()
    }

    @Test
    fun `a change that changes nothing writes no event`() {
        val facility = newFacility(clinicA)
        val ward = newDepartment(clinicA, facility.id)
        asTenant(clinicA) {
            organisation.changeFacility(facility.id, facility.names, facility.timeZone)
            organisation.switchOnFacility(facility.id)
            organisation.renameDepartment(ward.id, ward.names)
            organisation.switchOnDepartment(ward.id)
            organisation.switchOffDepartment(ward.id)
            organisation.switchOffDepartment(ward.id)
        }
        assertThat(eventsAbout(clinicA, facility.id.value).map { it.type }).containsExactly("FacilityAdded")
        assertThat(eventsAbout(clinicA, ward.id.value).map { it.type }).containsExactly("DepartmentAdded", "DepartmentSwitchedOff")
    }

    @Test
    fun `a change and its event are undone together when the work fails`() {
        val code = uniqueCode("ROLLED")
        var id: FacilityId? = null
        assertThatThrownBy {
            asTenant(clinicA) {
                id = organisation.addFacility(NewFacility(code, Names("منشأة", "Facility"), riyadh)).id
                throw IllegalStateException("the rest of the work failed")
            }
        }.hasMessage("the rest of the work failed")

        asTenant(clinicA) { assertThat(organisation.facility(code)).isNull() }
        assertThat(eventsAbout(clinicA, id!!.value)).isEmpty()
    }

    @Test
    fun `a refused change writes no event`() {
        val facility = newFacility(clinicA)
        newDepartment(clinicA, facility.id)
        assertThat(refusal { asTenant(clinicA) { organisation.switchOffFacility(facility.id) } }.reason).isEqualTo(Reason.HAS_ACTIVE_DEPARTMENTS)
        assertThat(refusal { newFacility(clinicA, facility.code) }.reason).isEqualTo(Reason.CODE_TAKEN)
        assertThat(eventsAbout(clinicA, facility.id.value).map { it.type }).containsExactly("FacilityAdded")
    }

    @Test
    fun `a facility's time zone stays a named region when it changes`() {
        val facility = newFacility(clinicA)
        assertThatThrownBy { asTenant(clinicA) { organisation.changeFacility(facility.id, facility.names, ZoneOffset.ofHours(3)) } }
            .isInstanceOf(IllegalArgumentException::class.java)
        asTenant(clinicA) { assertThat(organisation.facility(facility.id)!!.timeZone).isEqualTo(riyadh) }
    }

    // ---- Switching off and on ----

    @Test
    fun `a facility or a department is switched off only once nothing below it is switched on`() {
        val facility = newFacility(clinicA)
        val ward = newDepartment(clinicA, facility.id)
        val bay = newDepartment(clinicA, facility.id, parent = ward.id)

        assertThat(refusal { asTenant(clinicA) { organisation.switchOffFacility(facility.id) } }.reason).isEqualTo(Reason.HAS_ACTIVE_DEPARTMENTS)
        assertThat(refusal { asTenant(clinicA) { organisation.switchOffDepartment(ward.id) } }.reason).isEqualTo(Reason.HAS_ACTIVE_DEPARTMENTS)

        asTenant(clinicA) {
            assertThat(organisation.switchOffDepartment(bay.id).active).isFalse()
            assertThat(organisation.switchOffDepartment(ward.id).active).isFalse()
            assertThat(organisation.switchOffFacility(facility.id).active).isFalse()
            // Switched off, still there: records refer to it.
            assertThat(organisation.facility(facility.id)!!.active).isFalse()
            assertThat(organisation.departments(facility.id).map { it.id }).containsExactly(ward.id, bay.id)
        }
    }

    @Test
    fun `nothing is added or switched on under a facility or a department that is switched off`() {
        val facility = newFacility(clinicA)
        val ward = newDepartment(clinicA, facility.id)
        val bay = newDepartment(clinicA, facility.id, parent = ward.id)
        asTenant(clinicA) {
            organisation.switchOffDepartment(bay.id)
            organisation.switchOffDepartment(ward.id)
        }

        assertThat(refusal { newDepartment(clinicA, facility.id, parent = ward.id) }.reason).isEqualTo(Reason.PARENT_SWITCHED_OFF)
        assertThat(refusal { asTenant(clinicA) { organisation.switchOnDepartment(bay.id) } }.reason).isEqualTo(Reason.PARENT_SWITCHED_OFF)

        asTenant(clinicA) { organisation.switchOffFacility(facility.id) }
        assertThat(refusal { newDepartment(clinicA, facility.id) }.reason).isEqualTo(Reason.FACILITY_SWITCHED_OFF)
        assertThat(refusal { asTenant(clinicA) { organisation.switchOnDepartment(ward.id) } }.reason).isEqualTo(Reason.FACILITY_SWITCHED_OFF)

        asTenant(clinicA) {
            organisation.switchOnFacility(facility.id)
            organisation.switchOnDepartment(ward.id)
            assertThat(organisation.switchOnDepartment(bay.id).active).isTrue()
        }
    }

    @Test
    fun `a parent department is in the same facility`() {
        val first = newFacility(clinicA)
        val second = newFacility(clinicA)
        val wardOfFirst = newDepartment(clinicA, first.id)

        assertThat(refusal { newDepartment(clinicA, second.id, parent = wardOfFirst.id) }.reason).isEqualTo(Reason.NOT_FOUND)

        // Past the module: the database's own key refuses it too.
        assertThatThrownBy {
            asTenant(clinicA) {
                routing.jdbc.update(
                    "insert into department (tenant_id, facility_id, parent_id, code, name_ar, name_en, kind) values (?, ?, ?, 'X', 'س', 'X', 'ward')",
                    clinicA.value, second.id.value, wardOfFirst.id.value,
                )
            }
        }.isInstanceOf(DataAccessException::class.java).hasMessageContaining("department_tenant_id_facility_id_parent_id_fkey")
    }

    // ---- Two changes at once ----

    @Test
    fun `two changes to one facility's departments take turns`() {
        val facility = newFacility(clinicA)
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            // The first adds a department and keeps its transaction open.
            val adding = pool.submit {
                asTenant(clinicA) {
                    organisation.addDepartment(NewDepartment(facility.id, uniqueCode("D"), Names("قسم", "Department"), DepartmentKind.WARD))
                    holding.countDown()
                    release.await(30, TimeUnit.SECONDS)
                }
            }
            assertThat(holding.await(30, TimeUnit.SECONDS)).isTrue()

            // The second would switch the facility off. It must wait for the first, then see its department.
            val switchingOff = pool.submit<Reason?> { runCatching { asTenant(clinicA) { organisation.switchOffFacility(facility.id) } }.exceptionOrNull()?.let { (it as OrganisationChangeRefused).reason } }
            Thread.sleep(1000)
            assertThat(switchingOff.isDone).describedAs("the second waited for the first").isFalse()

            release.countDown()
            adding.get(30, TimeUnit.SECONDS)
            assertThat(switchingOff.get(30, TimeUnit.SECONDS)).isEqualTo(Reason.HAS_ACTIVE_DEPARTMENTS)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
        asTenant(clinicA) { assertThat(organisation.facility(facility.id)!!.active).isTrue() }
    }

    // ---- What the database itself refuses ----

    @Test
    fun `the core cannot delete a facility or a department`() {
        val facility = newFacility(clinicA)
        newDepartment(clinicA, facility.id)
        listOf("department", "facility").forEach { table ->
            assertThatThrownBy { asTenant(clinicA) { routing.jdbc.update("delete from $table where tenant_id = ?", clinicA.value) } }
                .describedAs(table).isInstanceOf(DataAccessException::class.java).rootCause().hasMessageContaining("permission denied for table $table")
        }
    }

    @Test
    fun `every kind the module offers is one the database takes, and reads back the same`() {
        val facility = newFacility(clinicA)

        DepartmentKind.entries.forEach { kind ->
            val added = newDepartment(clinicA, facility.id, kind = kind)
            assertThat(asTenant(clinicA) { organisation.department(added.id) }!!.kind).describedAs(kind.stored).isEqualTo(kind)
        }
    }

    @Test
    fun `the database refuses what the module refuses, whoever writes it`() {
        val facility = newFacility(clinicA)
        val insertFacility = "insert into facility (tenant_id, code, name_ar, name_en, time_zone) values (?, ?, ?, ?, ?)"
        val insertDepartment = "insert into department (tenant_id, facility_id, code, name_ar, name_en, kind) values (?, ?, ?, ?, ?, ?)"

        listOf(
            listOf("lower-case", "مثال", "Example", "Asia/Riyadh") to "facility_code",
            listOf("OK1", " مثال", "Example", "Asia/Riyadh") to "facility_name_ar",
            listOf("OK2", "مثال", "Two\nlines", "Asia/Riyadh") to "facility_name_en",
            listOf("OK3", "مثال", "Example", "+03:00") to "facility_time_zone",
        ).forEach { (values, constraint) ->
            assertThatThrownBy { asTenant(clinicA) { routing.jdbc.update(insertFacility, clinicA.value, *values.toTypedArray()) } }
                .describedAs(constraint).isInstanceOf(DataAccessException::class.java).hasMessageContaining(constraint)
        }
        assertThatThrownBy { asTenant(clinicA) { routing.jdbc.update(insertFacility, clinicA.value, "LONG", "ا".repeat(201), "Example", "Asia/Riyadh") } }
            .isInstanceOf(DataAccessException::class.java).hasMessageContaining("facility_name_ar")

        assertThatThrownBy { asTenant(clinicA) { routing.jdbc.update(insertDepartment, clinicA.value, facility.id.value, "X1", "قسم", "Unit", "canteen") } }
            .isInstanceOf(DataAccessException::class.java).hasMessageContaining("department_kind")
        assertThatThrownBy { asTenant(clinicA) { routing.jdbc.update(insertDepartment, clinicA.value, facility.id.value, "x2", "قسم", "Unit", "ward") } }
            .isInstanceOf(DataAccessException::class.java).hasMessageContaining("department_code")

        val ward = newDepartment(clinicA, facility.id)
        assertThatThrownBy { asTenant(clinicA) { routing.jdbc.update("update department set parent_id = id where tenant_id = ? and id = ?", clinicA.value, ward.id.value) } }
            .isInstanceOf(DataAccessException::class.java).hasMessageContaining("department_not_its_own_parent")
    }
}
