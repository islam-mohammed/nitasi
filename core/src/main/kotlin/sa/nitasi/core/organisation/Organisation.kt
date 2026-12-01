package sa.nitasi.core.organisation

import java.time.ZoneId
import java.util.UUID

// The public side of the organisation module: what other modules may use. Everything here is for
// the tenant bound to the current work (sa.nitasi.core.tenancy.CurrentTenant); there is no way to
// name another tenant.

/** Looks up the current tenant's facilities and departments. Every call needs a tenant bound. */
interface OrganisationDirectory {

    /** The facility, switched on or off, or null if the current tenant has none with this ID. */
    fun facility(id: FacilityId): Facility?

    /** The facility with this code, or null. */
    fun facility(code: Code): Facility?

    /** Every facility, switched on or off, ordered by code. */
    fun facilities(): List<Facility>

    /** The department, switched on or off, or null if the current tenant has none with this ID. */
    fun department(id: DepartmentId): Department?

    /** Every department of the facility, switched on or off, ordered by code. Empty for an unknown facility. */
    fun departments(facility: FacilityId): List<Department>
}

/**
 * Changes the current tenant's facilities and departments. Each change that changes something
 * writes one event to the outbox in the same transaction (see [OrganisationEvents]); a change
 * that changes nothing, such as switching off what is already off, writes none.
 *
 * A refusal is an [OrganisationChangeRefused]; input that breaks a rule of [Code] or [Names] is
 * refused when it is made, with an [IllegalArgumentException].
 */
interface OrganisationChanges {

    fun addFacility(facility: NewFacility): Facility

    /** Gives the facility new names and a new time zone. Its code never changes. */
    fun changeFacility(id: FacilityId, names: Names, timeZone: ZoneId): Facility

    /** Refused while one of its departments is switched on. */
    fun switchOffFacility(id: FacilityId): Facility

    fun switchOnFacility(id: FacilityId): Facility

    /** Refused if the facility, or the parent department, is switched off. */
    fun addDepartment(department: NewDepartment): Department

    /** Gives the department new names. Its code, kind, facility and parent never change. */
    fun renameDepartment(id: DepartmentId, names: Names): Department

    /** Refused while a department under it is switched on. */
    fun switchOffDepartment(id: DepartmentId): Department

    /** Refused while its facility, or its parent department, is switched off. */
    fun switchOnDepartment(id: DepartmentId): Department
}

data class FacilityId(val value: UUID)

data class DepartmentId(val value: UUID)

/**
 * One site of the tenant where care is given, such as a hospital or a branch clinic. Records
 * refer to it, so it is switched off, never deleted.
 */
data class Facility(
    val id: FacilityId,
    val code: Code,
    val names: Names,
    val timeZone: ZoneId,
    val active: Boolean,
)

/** A unit inside one facility, such as a ward or the pharmacy, possibly under another department of that facility. */
data class Department(
    val id: DepartmentId,
    val facility: FacilityId,
    val parent: DepartmentId?,
    val code: Code,
    val names: Names,
    val kind: DepartmentKind,
    val active: Boolean,
)

data class NewFacility(val code: Code, val names: Names, val timeZone: ZoneId) {
    init {
        TimeZones.requireRegion(timeZone)
    }
}

data class NewDepartment(
    val facility: FacilityId,
    val code: Code,
    val names: Names,
    val kind: DepartmentKind,
    val parent: DepartmentId? = null,
)

/**
 * The kinds of department, as the clinical advisor gave them on 1 December 2026 (docs/tenancy.md).
 * The database holds the same list. Each kind is one category; a tenant has as many departments
 * of a kind as it needs, such as a cardiology and a paediatric clinic, or registration and billing
 * under administration.
 *
 * A kind describes the hospital as it is run, never what a claim says, and no claim code is
 * derived from it (docs/tenancy.md). A claim's encounter class comes from the encounter, and a
 * payer's department code from a mapping that billing and claims keep for each department.
 */
enum class DepartmentKind(val stored: String) {
    /** Scheduled consultations and specialty clinics. */
    OUTPATIENT_CLINIC("outpatient_clinic"),
    /** Unscheduled acute and trauma care, and triage, around the clock. */
    EMERGENCY("emergency"),
    /** Bedded procedures and infusions with no overnight stay: day surgery, endoscopy, chemotherapy, dialysis. */
    DAY_CARE("day_care"),
    /** General medical and surgical beds for overnight stays. */
    WARD("ward"),
    /** High-acuity beds: ICU, NICU, PICU, CCU. */
    CRITICAL_CARE("critical_care"),
    /** Operating theatres, catheterisation laboratory, labour and delivery. */
    PROCEDURAL_UNIT("procedural_unit"),
    /** Pathology, blood bank, microbiology, biochemistry. */
    LABORATORY("laboratory"),
    /** X-ray, CT, MRI, ultrasound, nuclear medicine. */
    IMAGING("imaging"),
    /** Medicines dispensed to inpatients and outpatients. */
    PHARMACY("pharmacy"),
    /** Physiotherapy, occupational therapy, speech therapy. */
    REHABILITATION("rehabilitation"),
    /** Registration, medical records, billing and claims, finance, IT and other support. */
    ADMINISTRATION("administration"),
    ;

    companion object {
        fun fromStored(stored: String): DepartmentKind =
            entries.firstOrNull { it.stored == stored } ?: throw IllegalArgumentException("Unknown department kind: $stored")
    }
}

/**
 * The short code people use for a facility or a department, such as `RUH-MAIN` or `ER`: one to
 * twenty capital Latin letters, digits and hyphens, starting and ending with a letter or digit.
 * Latin so that it reads the same on an Arabic and an English screen.
 */
class Code private constructor(val value: String) {

    override fun equals(other: Any?): Boolean = other is Code && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = value

    companion object {
        private val FORMAT = Regex("[A-Z0-9]([A-Z0-9-]{0,18}[A-Z0-9])?")

        fun of(text: String): Code {
            require(FORMAT.matches(text)) {
                "A code is 1 to 20 capital Latin letters, digits and hyphens, starting and ending with a letter or digit"
            }
            return Code(text)
        }
    }
}

/**
 * A name in Arabic and in English, as people see it. Each has at least one character, at most
 * 200, no space at either end and no control character such as a line break.
 */
data class Names(val arabic: String, val english: String) {

    init {
        requireName(arabic, "Arabic")
        requireName(english, "English")
    }

    companion object {
        const val MAXIMUM_LENGTH = 200

        /** Names with the spaces at either end removed. */
        fun of(arabic: String, english: String) = Names(arabic.trim(), english.trim())

        private fun requireName(name: String, language: String) {
            require(name.isNotEmpty()) { "The $language name is empty" }
            require(name == name.trim()) { "The $language name has a space at one end" }
            require(name.none { Character.isISOControl(it) }) { "The $language name holds a control character" }
            require(name.codePointCount(0, name.length) <= MAXIMUM_LENGTH) { "The $language name is longer than $MAXIMUM_LENGTH characters" }
        }
    }
}

/** A facility's time zone is a named region, such as Asia/Riyadh, never a bare offset. */
internal object TimeZones {
    fun requireRegion(zone: ZoneId) {
        require('/' in zone.id && zone.id in ZoneId.getAvailableZoneIds()) {
            "A facility's time zone is a named region, such as Asia/Riyadh, not ${zone.id}"
        }
    }
}

/** Why a change was refused. */
class OrganisationChangeRefused(val reason: Reason, message: String) : RuntimeException(message) {
    enum class Reason {
        /** No such facility or department for the current tenant. */
        NOT_FOUND,

        /** The code is already used: by another facility of the tenant, or another department of the facility. */
        CODE_TAKEN,

        /** The facility is switched off. */
        FACILITY_SWITCHED_OFF,

        /** The parent department is switched off. */
        PARENT_SWITCHED_OFF,

        /** A department below is still switched on. */
        HAS_ACTIVE_DEPARTMENTS,
    }
}

/**
 * The events the module writes to the outbox (`outbox_event`), one for each change, in the same
 * transaction as the change. The aggregate is `Facility` or `Department` and its ID; the tenant
 * is the row's own. The payload is the record as it stands after the change, with
 * `schemaVersion` 1: for a facility `facilityId`, `code`, `nameAr`, `nameEn`, `timeZone`,
 * `active`; for a department `departmentId`, `facilityId`, `parentId` (or null), `code`,
 * `nameAr`, `nameEn`, `kind`, `active`. Schemas and their checks come with the event catalogue
 * (P1-08).
 */
object OrganisationEvents {
    const val FACILITY = "Facility"
    const val DEPARTMENT = "Department"

    const val FACILITY_ADDED = "FacilityAdded"
    const val FACILITY_CHANGED = "FacilityChanged"
    const val FACILITY_SWITCHED_OFF = "FacilitySwitchedOff"
    const val FACILITY_SWITCHED_ON = "FacilitySwitchedOn"

    const val DEPARTMENT_ADDED = "DepartmentAdded"
    const val DEPARTMENT_RENAMED = "DepartmentRenamed"
    const val DEPARTMENT_SWITCHED_OFF = "DepartmentSwitchedOff"
    const val DEPARTMENT_SWITCHED_ON = "DepartmentSwitchedOn"
}
