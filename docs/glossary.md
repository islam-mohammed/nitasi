# Glossary: the name Nitasi uses for each thing

A clinic or a hospital has several words for one thing, and one word for several things. This page
fixes one name for each. The owner accepted these names on 15 December 2026. They come from the
owner's page of drawn workflows,
[Nitasi Care Workflows](https://claude.ai/artifact/8MFKRWynH66vHHU4eEaQQB), which shows where each
thing is made and used.

## How to use it

- Use these names in code, events, documents and screens. One thing has one name.
- A pull request that introduces a new thing adds its name here.
- Changing a name on this page needs the owner's agreement.
- This page names things. It designs no table and no screen, and it approves no clinical workflow.
  A change to a clinical workflow still needs a clinical advisor's approval.
- The Arabic names are working names until a native-speaking clinical advisor has confirmed each
  one. The text of the screens is kept in `web/src/i18n.ts`, in both languages.
- The last column says where the thing is built or planned: a module, a document or a plan task.
  **New** there marks a name that was not in the code, the documents or the plan before
  15 December 2026.

## The decisions behind the names

1. **Encounter and visit.** "Encounter" is the record: in the code, in events and on a claim.
   Screens say "visit" for an outpatient, dental, home or virtual encounter, and "admission" for a
   day case or an inpatient stay. Before that, the code said "encounter" and the plan (P2-10) said
   "visit" for the same thing.
2. **Day case, not short stay.** The class's code on NPHIES is SS, which HL7 calls "short stay".
   NPHIES itself titles the class "Day Case", and hospitals say day case.
3. **Six encounter classes:** outpatient, emergency, day case, inpatient, home care and virtual.
4. **Billing line is the word for a charge.** Screens never say "charge".
5. **Two kinds of order for medicines, and two kinds of move.** A prescription is taken away by
   the patient; a medication order is given dose by dose by a nurse. A transfer stays inside the
   facility; a transfer out leaves it.
6. **Event names** follow the organisation module: the thing, then what happened to it, as in
   `PatientAdmitted` or `ResultReleased`. The event catalogue (P1-08) fixes each exact name.

## People and places

| Name | Arabic | What it is | What starts it | What ends it | Who records it | Notes |
| --- | --- | --- | --- | --- | --- | --- |
| Patient | المريض | One person who receives care. One record per person at a customer, however many times they come. | First registration. | Never closed. Two records of the same person are merged. | Receptionist | Patients module, P2-01 |
| Medical record number | رقم الملف الطبي | The number this customer gives the patient. The national ID, Iqama or passport number is kept beside it. | Issued at registration, from the customer's own counter. | Never reused. | Nitasi | P2-01 |
| Unidentified patient | مريض مجهول الهوية | A temporary record for someone who cannot be identified yet, so that care is not delayed. | Fast registration in Emergency. | Identity confirmed, then merged into the real record. | Receptionist or triage nurse | **New.** P4-16 describes it without naming it |
| Facility, department | المنشأة، القسم | A site where care is given, and a unit inside it. A department is one of eleven kinds, from outpatient clinic to administration. | Set up by the customer. | Switched off, never deleted. | The customer's administrator | Organisation module |
| Clinician | الممارس الصحي | A doctor, dentist, nurse, pharmacist or technician who holds a professional licence. | Licence recorded. | Licence expires, or the person leaves. | The customer's administrator | P2-06, P2-30 |
| Payer | جهة الدفع | Whoever pays the bill other than the patient: an insurer, a company managing claims for one, an employer or a government programme. | Contract signed. | Contract ends. | Billing administrator | P2-25 |
| Coverage | التغطية التأمينية | A patient's insurance: payer, policy, member number and class. | Recorded at registration. | The policy ends. | Receptionist | P2-04, "insurance coverage" |

## The contact with the patient

| Name | Arabic | What it is | What starts it | What ends it | Who records it | Notes |
| --- | --- | --- | --- | --- | --- | --- |
| Appointment | الموعد | A promise of a future visit: a patient, a clinician or room, and a time. It is not yet care. | Booking. | Check-in, cancellation or no-show. | Receptionist, or the patient in the app | Scheduling module |
| Walk-in | حضور بدون موعد | An arrival with no appointment. The patient joins the queue. | Arrival. | Check-in. | Receptionist | P2-07 |
| Check-in | تسجيل الحضور | The patient is here and their identity is confirmed. This is the moment an outpatient encounter starts. | At the front desk. | It is a moment, not a period. | Receptionist | P2-08 |
| Encounter |  | One continuous contact between a patient and the facility, of one class. Every note, order, result and billing line belongs to exactly one encounter. | Check-in, arrival in Emergency, or admission. | The clinician closes it, or the patient is discharged. | Nitasi opens it; a clinician closes it | Decision 1. Not a word on screens, so it has no Arabic name |
| Visit | الزيارة | The everyday word, on screens, for an outpatient, dental, home or virtual encounter. | As the encounter. | As the encounter. |  | P2-10. Decision 1 |
| Encounter class | نوع الزيارة | Which of six kinds an encounter is. The class decides the rules, the screens and how it is claimed. The six classes follow. | Set when the encounter starts. | A change of class starts a new encounter. | Nitasi, from where the patient is | [tenancy.md](tenancy.md) |
| Episode of care | حلقة الرعاية | The encounters that belong to one health problem: a pregnancy, a dental treatment plan, an operation with its follow-up visits. NPHIES asks for an episode number on every claim. | The first encounter for the problem. | The problem is resolved, or the plan is closed. | Nitasi links them; a clinician confirms | **New.** |
| First visit, follow-up visit | زيارة أولى، زيارة متابعة | Whether this is the first encounter for a problem or a later one. Payers price them differently, and NPHIES requires the mark on outpatient, home and virtual claims. |  |  | Nitasi proposes; the receptionist confirms | **New.** NPHIES: initial or subsequent service event |
| Triage | الفرز | Sorting emergency arrivals by urgency into five levels, so that the sickest are seen first. | A nurse assesses the patient on arrival. | Repeated whenever the patient changes. | Triage nurse | P4-16 |

## The six encounter classes

Read in NPHIES's guide: it has one set of rules per class and calls them Ambulatory, Emergency, Day
Case, In-Patient, Home Care and Telemedicine. The class comes from what happened to the patient,
never from the department's name.

| Name | Arabic | What it is | What starts it | What ends it | Who records it | Notes |
| --- | --- | --- | --- | --- | --- | --- |
| Outpatient | العيادات الخارجية | The patient comes, is seen and leaves. No bed. NPHIES code AMB. | Check-in. | The clinician closes the visit. | Receptionist starts; physician or dentist ends | [tenancy.md](tenancy.md) |
| Emergency | الطوارئ | Unplanned, urgent care in the Emergency department. NPHIES code EMER. | Arrival, with the time and the means of arrival. | The emergency decision: home, admitted, transferred, left, or died. | Triage nurse starts; emergency physician ends | [tenancy.md](tenancy.md) |
| Day case | حالات اليوم الواحد | The patient is given a bed for a planned procedure or infusion and leaves the same day. NPHIES code SS, which NPHIES titles "Day Case". | Admission to a day-care bed. | Discharge the same day. A patient who stays overnight becomes an inpatient. | Admission clerk starts; physician ends | **New.** Decision 2 |
| Inpatient | التنويم | The patient is admitted to a bed and stays at least one night. NPHIES code IMP. | Admission. | Discharge. | Admission clerk starts; physician ends | [tenancy.md](tenancy.md) |
| Home care | الرعاية المنزلية | Staff go to the patient's home. NPHIES code HH. | Staff arrive. | Staff leave. | Home-care nurse | **New.** |
| Virtual | الرعاية الافتراضية | Patient and clinician are in different places, on video or by phone. NPHIES code VR, titled "Telemedicine". | The call starts. | The call ends. | Physician | **New.** |

## Movements of a patient

| Name | Arabic | What it is | What starts it | What ends it | Who records it | Notes |
| --- | --- | --- | --- | --- | --- | --- |
| Admission | التنويم | Giving a patient a bed for inpatient or day-case care. It starts that encounter. | The physician's admission order. | A bed is assigned and the ward receives the patient. | Physician orders; admission clerk registers | P4-13 |
| Ward, room, bed | الجناح، الغرفة، السرير | Where an admitted patient is. A bed is occupied, being cleaned, free or out of use. |  |  | Bed manager | P4-13 |
| Transfer | النقل | A move inside the facility, to another bed, ward or unit. The encounter continues. Every move is timed, because intensive care hours and room charges come from these times. | A transfer order. | The new unit receives the patient. | Nurse or bed manager | P4-13 |
| Transfer out | التحويل إلى منشأة أخرى | A move to another facility. It ends the encounter here. | The decision, and the other facility's acceptance. | The patient leaves. | Physician; admission clerk | **New.** The plan's "transfer" does not separate the two |
| Leave | إجازة مؤقتة | An approved absence during a stay. The bed is kept. Leave days are taken off the length of stay. | The patient goes out on leave. | The patient returns. | Nurse | **New.** |
| Discharge | الخروج | The end of an emergency, day-case or inpatient encounter, with its outcome recorded: home, transferred, left against medical advice, or died. | The physician's discharge order. | The patient leaves and the bed is released. | Physician orders; nurse completes | P4-13 |
| Discharge summary | ملخص الخروج | The doctor's account of the stay: why, what was done, the medicines to continue, the follow-up. | Drafted before discharge. | Signed. | Physician | P4-15 |
| Referral | الإحالة | A request that another clinician or facility takes on the patient, with the reason and a summary. It can come in or go out. | The referral is written. | A reply arrives, or the other side takes over. | Physician | P2-15, "referral letters" |
| Death | الوفاة | An encounter that ends with the patient's death. The time, the certifying physician and the cause are recorded. NPHIES requires the cause when the outcome is "died". |  |  | Physician | **New.** No plan task names it |

## Clinical work

| Name | Arabic | What it is | What starts it | What ends it | Who records it | Notes |
| --- | --- | --- | --- | --- | --- | --- |
| Chart | ملف المريض | Everything recorded about a patient, as a summary and a timeline. |  |  |  | P2-12 |
| Problem, allergy, vital signs, diagnosis | المشكلة، الحساسية، العلامات الحيوية، التشخيص | The centre of the chart. A diagnosis is coded; in Saudi Arabia with ICD-10-AM. | Recorded during an encounter. | Problems and allergies stay until resolved. | Nurse and physician | P2-10 |
| Clinical note | الملاحظة السريرية | What a clinician writes about an encounter. Once signed it is never overwritten, only amended. | Drafted. | Signed. | Clinician | P2-11 |
| Order | الطلب | A clinician's request that something be done for the patient: a test, an image, a procedure or a medicine. | Signed. | Completed, cancelled or expired. | Physician or dentist | Orders module |
| Order set | مجموعة طلبات | A ready-made group of orders for a common situation. |  |  |  | P4-01 |
| Specimen | العيّنة | What is taken from the patient for a laboratory test, labelled with the patient and the order. | Collected. | Reported, then stored or discarded. | Nurse or phlebotomist | P4-02 |
| Result | النتيجة | The laboratory's answer to an order. It is validated twice, then released. | Produced. | Released. A later correction keeps the old value. | Laboratory technologist | P4-03 |
| Critical result | نتيجة حرجة | A result that signals danger now. It is phoned through and escalated until someone acknowledges it. | Validation finds it. | A clinician acknowledges it. | Laboratory technologist | P4-01, P4-03 |
| Study, report | الدراسة، التقرير | Imaging's answer to an order: the images, called a study, and the radiologist's signed report. | Images taken. | Report signed. | Radiographer; radiologist | P4-19, P4-20 |
| Prescription | الوصفة الطبية | An order for medicines that the patient takes away. | Signed. | Dispensed, expired or cancelled. | Physician or dentist | P2-13 |
| Medication order | الأمر الدوائي | An order for medicines that nurses give to an admitted patient. | Signed. | Stopped, or the patient is discharged. | Physician | **New.** The plan says "admission orders" |
| Dispensing | صرف الدواء | The pharmacy checks, prepares, labels and hands over a medicine. | A signed prescription or order reaches the pharmacy. | Handed over, or sent to the ward. | Pharmacist | P4-08 |
| Medication administration | إعطاء الدواء | A nurse gives one dose to one patient and records it. The list of doses due and given is the medication record. | A dose falls due. | Given, held or refused, with the reason. | Nurse | **New.** The plan says "giving medicines with barcode checks" |
| Procedure | الإجراء | Something done to the patient: a filling, an endoscopy, an operation. | Ordered and consented. | Completed and recorded. | The clinician who does it | P2-16, P2-21 |
| Treatment plan | خطة العلاج | In dentistry: procedures by tooth and surface, in stages, with a cost estimate and the patient's consent. | The dentist builds it. | Completed or stopped. | Dentist | P2-18 |
| Care plan | خطة الرعاية التمريضية | The nursing goals and tasks for one admitted patient. | Admission assessment. | Discharge. | Nurse | P4-14 |
| Consent | الإقرار بالموافقة | The patient's signed agreement to a treatment, after it has been explained. | Explained and signed. | The treatment is done, or consent is withdrawn. | The clinician who explains it | P2-05 |
| Urgency of an operation | درجة استعجال العملية | How soon an operation must start: immediate (at once), urgent (within hours) or planned. It sets the place on the theatre list. | The surgeon decides to operate. | The operation starts. | Surgeon | **New.** It came with the page's drawing of emergency surgery (J11) |

## Money

| Name | Arabic | What it is | What starts it | What ends it | Who records it | Notes |
| --- | --- | --- | --- | --- | --- | --- |
| Service, price list | الخدمة، قائمة الأسعار | Something that can be billed, with its code, and what it costs: the cash price, and the price under each payer contract. |  |  | Billing administrator | P2-22 |
| Billing line | بند الفوترة | One service done for one patient, priced, and split between the payer and the patient. Hospitals often call it a charge. Nitasi creates it by itself when the work is done. | The service is performed. | It is invoiced or claimed. | Nitasi, from events | P2-23. This is the "charge" |
| Eligibility check | التحقق من الأهلية | Asking the payer whether the policy is in force and what it covers. | Request sent. | Answer received. | Receptionist; Nitasi sends it | P3-08 |
| Prior authorisation | الموافقة المسبقة | The payer's approval, before a service is given, that it will pay. It has a number and an expiry date. | Request sent. | Used, expired, rejected or cancelled. | Insurance officer | P3-09 |
| Patient share | حصة المريض | What the patient pays under the policy: a co-payment, a deductible, and anything not covered. |  |  | Nitasi, from the payer contract | P2-25 |
| Deposit | دفعة مقدمة | Money taken at admission against the final bill. | Admission. | Applied to the final invoice; the rest refunded. | Cashier | P4-18 |
| Invoice, payment, receipt | الفاتورة، الدفعة، الإيصال | The bill to whoever pays, the money received, and the proof given for it. |  |  | Cashier | P2-24 |
| Credit note, refund | إشعار دائن، استرداد | The only way to correct an invoice once it is issued. |  |  | Cashier | P2-24 |
| Interim bill | فاتورة مرحلية | A bill part-way through a long stay. |  |  | Cashier | P4-18 |
| Package | باقة | One fixed price for a whole episode, such as a normal delivery. |  |  | Billing administrator | P4-18 |
| Coding | الترميز الطبي | Turning the signed record into standard codes: diagnoses in ICD-10-AM and procedures in the Saudi Billing System. The codes decide what the payer pays. | The record is signed. | The claim is built. | Coder | **New.** No plan task names the coder's work |
| Diagnosis group | المجموعة التشخيصية | One group, with one price, for a whole inpatient stay. It is worked out from the codes and the measured stays. Saudi Arabia uses AR-DRG. | After coding. |  | Nitasi, from the codes | P4-18 |
| Claim | المطالبة | The bill sent to the payer for its share. NPHIES has five types: institutional, professional, oral, pharmacy and vision. | Built when the encounter closes. | Paid, rejected for good, or cancelled. | Biller | P3-10 |
| Payer answer | ردّ جهة الدفع | The payer's decision on each line of a claim or an approval request: approved, partly approved or rejected, with a reason. |  |  | Arrives from the payer | **New.** The plan says "rejections with reasons" |
| Payer question | استفسار جهة الدفع | The payer asks for more information or documents before it decides. |  |  | Insurance officer or biller answers | P3-11 |
| Resubmission | إعادة التقديم | A corrected claim, sent again and linked to the first one. |  |  | Biller | P3-10 |
| Payment notice, reconciliation | إشعار الدفع، التسوية | The payer says which claims a payment covers, and billing matches the money to each line. |  |  | Biller | P3-12 |

## Measured stays

These numbers are never typed in from memory. Nitasi works them out from times that staff record as
they work, and a coder confirms them before the claim goes. On an inpatient claim they can change
the diagnosis group, and so the price.

| Name | Arabic | What it is | What starts it | What ends it | Who records it | Notes |
| --- | --- | --- | --- | --- | --- | --- |
| Length of stay | مدة الإقامة | The days of an inpatient encounter. | Admission. | Discharge. Leave days are taken off. | Nitasi, from admission and discharge | **New.** |
| Estimated length of stay | مدة الإقامة المتوقعة | The days the doctor expects at admission. NPHIES requires it for inpatient and day-case encounters, in days. | Admission order. |  | Physician | **New.** |
| Bed day | يوم سرير | One day's room charge for an occupied bed. |  |  | Nitasi, each day | **New.** The plan says "room charges" |
| Intensive care hours | ساعات العناية المركزة | The hours spent in a critical-care bed. A field of an institutional claim on NPHIES. | Transfer into the unit. | Transfer out. Several stays in one admission are added. | Nitasi, from the transfers | **New.** NPHIES: "icu-hours" |
| Ventilation hours | ساعات التنفس الاصطناعي | The hours on a breathing machine through a tube in the windpipe. A field of an institutional claim on NPHIES. How it is counted is not settled; see the end of this page. | The tube goes in, or a ventilated patient arrives. | The tube comes out; or discharge, transfer out, or death. | Nurse or respiratory therapist records the times; coder confirms the total | **New.** NPHIES: "ventilation-hours" |
| Birth weight, admission weight | وزن الولادة، وزن الدخول | A newborn's first weight, and an infant's weight on admission in the first year of life. Both go on the claim. |  |  | Midwife or nurse | **New.** NPHIES: "birth-weight", "admission-weight" |
| Emergency times | أوقات الطوارئ | Arrival, triage, first seen by a doctor, decision, departure. NPHIES requires the triage time and the start of emergency care. |  |  | Nitasi, as each step is recorded | **New.** |
| Theatre times | أوقات العمليات | Into the room, anaesthesia start, incision, closure, anaesthesia end, out of the room. |  |  | Theatre nurse and anaesthetist | **New.** |

## Roles

In a small clinic one person plays several of these roles. The roles stay the same.

| Role | What they do | Notes |
| --- | --- | --- |
| Receptionist | Front desk: books, registers, checks in. The plan says "front desk". | **New.** |
| Admission clerk | Registers admissions and discharges. In a small hospital, the receptionist does it. | **New.** |
| Bed manager | Knows the state of every bed and assigns them. Often a senior nurse. | **New.** |
| Nurse | Triage, clinic, ward, intensive care, theatre and home-care nurses. |  |
| Charge nurse | Leads a ward's nurses for one shift. | **New.** |
| Midwife | Cares for the mother through labour, birth and after. | **New.** |
| Physician | A doctor: consultant, specialist or resident; emergency doctor, intensivist, obstetrician. The plan says "doctor". |  |
| Paediatrician | The newborn's doctor. | **New.** |
| Surgeon | The doctor who operates. | **New.** |
| Anaesthetist | Puts the patient to sleep, keeps them safe and wakes them. | **New.** |
| Dentist | With a dental assistant or hygienist. |  |
| Respiratory therapist | Runs the breathing machines. Where a hospital has none, the intensive care nurse does it. | **New.** |
| Pharmacist | Checks, prepares and hands over medicines, with pharmacy technicians. |  |
| Laboratory technologist | Receives specimens, runs tests, validates the run. The plan says "technician". | **New.** |
| Laboratory physician | A pathologist. Gives the medical validation of a result. | **New.** |
| Blood bank technologist | Matches donor blood to the patient and issues it. | **New.** |
| Radiographer | Takes the images. | **New.** |
| Radiologist | The doctor who reads the images and signs the report. | **New.** |
| Insurance officer | Gets approvals from payers and answers their questions. | **New.** |
| Coder | Turns the signed record into the standard codes that a claim carries. | **New.** |
| Biller | Builds, sends, corrects and follows claims. The plan says "billers". |  |
| Cashier | Takes payments, gives receipts and refunds, closes the shift. |  |

## Outside the facility

| Name | What it is |
| --- | --- |
| Payer | An insurer, a company that manages claims for one, an employer or a government programme. |
| NPHIES | Saudi Arabia's national platform for eligibility, approvals, claims and payments between providers and payers. |
| ZATCA | Saudi Arabia's tax authority. Every invoice is cleared by it or reported to it. |
| Wasfaty | Saudi Arabia's national e-prescription service. |
| Other facility | A hospital, clinic or laboratory that refers to us or takes our referral. |

## Not settled

- **The Arabic names.** They wait for a native-speaking clinical advisor. One case for the advisor
  to separate: "admission" and "inpatient" share the working name التنويم.
- **Event names.** The style is decided. Each exact name is fixed by the event catalogue (P1-08).
- **How the measured stays are counted.** The claims and coding specialist (P3-25) confirms the
  rules below before any counter is built.
  - Read on 14 December 2026 in NPHIES's guide (Healthcare Financial Services IG 1.0.0, generated
    3 December 2025, <https://portal.nphies.sa/ig/>): an institutional claim carries ICU hours and
    ventilation hours, each in hours, the estimated length of stay in days and the birth weight in
    kilograms. The guide gives no rule for counting them.
  - Saudi Arabia codes with ICD-10-AM and the Australian Coding Standards, whose standard 1006
    covers ventilation. Its text is licensed and was not read.
  - Read in Western Australia's Department of Health coding rules 0725/90 and 0725/92, which quote
    that standard: a break of one hour or less is ignored, the time spent weaning counts, and the
    total is in whole completed hours, rounded down.
  - Second-hand, from summaries of Queensland's and Victoria's guides: the count starts when the
    tube goes in or a ventilated patient arrives, and ends when the tube comes out, or at
    discharge, transfer out or death. Ventilation for an operation counts only if it goes on for
    more than 24 hours after surgery.
  - Not verified: that breathing support through a mask is not added; the bands at 24 and 96
    hours; that intensive care hours run from the transfer in to the transfer out, with several
    stays added; and that length of stay is the date of discharge minus the date of admission,
    less leave days.
- **The urgency of an operation.** The three values are Nitasi's own. Read on 15 December 2026,
  through a fetch tool, on the page of NCEPOD, a UK body: its scale is immediate, urgent, expedited
  and elective. Which scale Saudi hospitals use was not verified. A clinical advisor says whether
  three values are enough.
- **A change of class on a claim.** NPHIES's guide, in the pages read, does not say whether an
  emergency visit that becomes an admission is one claim or two, or how soon a payer must be told
  of an emergency admission.
- **Egypt and the UAE.** The names are the same in every country. The codes behind them differ and
  come from the country pack. Nothing was verified for Egypt.
