# Release notes

[สารบัญเอกสาร](../README.md) · [GitHub Releases](https://github.com/kantapon-sam/BotGetLog_Multi/releases)

รายการด้านล่างเป็นบันทึกที่มีอยู่ใน repository และเก็บเนื้อหาเดิมไว้ครบ
รุ่นอื่นดูรายละเอียดและไฟล์ดาวน์โหลดได้ที่ GitHub Releases

## รุ่นปัจจุบัน

- [1.2.61](release-1.2.61.md) — อ่านระยะ SFP ของ ZTE ได้ทั้งเมตรและกิโลเมตร รวมถึงค่าทศนิยม และแยกค่ากำลังแสงตามพอร์ต
- [1.2.60](release-1.2.60.md) — เก็บเพื่อนบ้าน LLDP หลายตัวบนพอร์ต TRUE เดียวกัน พร้อมหมายเลขพอร์ตของแต่ละตัว
- [1.2.59](release-1.2.59.md) — เก็บข้อมูลฝั่งที่เก่ากว่าซ้ำได้หนึ่งครั้งหลังงาน Rx เมื่อยืนยันว่า LLDP เห็นฝั่งเดียวและพอร์ตเป็น UP/DOWN
- [1.2.58](release-1.2.58.md) — Windows ตรวจตารางเทียบไซต์และปรับชุดคำสั่งใน Input ให้ตรงกับรุ่นที่เผยแพร่
- [1.2.57](release-1.2.57.md) — จัดกลุ่ม Free Port ของ Huawei ตาม Port BW รวมความเร็วต่ำกว่า 100G ของ 40GE, 50GE และ 50|100GE ในกลุ่ม 10G
- [1.2.56](release-1.2.56.md) — รุ่นร่างก่อนปรับเกณฑ์ ใช้ 1.2.57 สำหรับการติดตั้ง
- [1.2.55](release-1.2.55.md) — ตรวจค่าแสงแยกรายเลนและยืนยันเพื่อนบ้าน Huawei ทั้ง TRUE และ DTAC
- [1.2.54](release-1.2.54.md) — แก้คอลัมน์ LLDP เลื่อนเมื่อชื่อพอร์ตปลายทางของ Huawei มีจุลภาคหรือเครื่องหมายคำพูด
- [1.2.53](release-1.2.53.md) — TRUE Link Optical ตรวจสอบคู่พอร์ต Huawei ที่พบ LLDP Neighbor หลายตัว
- [1.2.52](release-1.2.52.md) — TRUE ZTE ตรวจสิทธิ์คำสั่งก่อนใช้ Enable และแก้การเทียบเลขรุ่น Auto Update
- [1.2.51](release-1.2.51.md) — DTAC LLDP Auto ใช้ log ที่เก็บครบจากวันก่อนหน้าได้ทั้งโหนดเริ่มต้นและเพื่อนบ้าน
- [1.2.50](release-1.2.50.md) — DTAC LLDP Auto ยืนยันชื่อจาก prompt และ Loopback IP แล้วแก้ชื่อในไฟล์ต้นทาง ชื่อ log และรายงาน
- [1.2.49](release-1.2.49.md) — DTAC LLDP Auto ใช้ชื่อจากฐานข้อมูลตาม IP และกู้ log ชื่อเก่าที่ตรวจผ่าน
- [1.2.48](release-1.2.48.md) — DTAC LLDP Auto ข้ามโหนดที่ติดต่อไม่ได้ระหว่างตรวจบัญชี และนำไปลองใหม่โดยไม่รอให้กดปุ่ม
- [1.2.47](release-1.2.47.md) — DTAC LLDP Auto ตรวจ log ของวันนี้ก่อนเชื่อมต่อ เก็บเฉพาะที่ขาดและรวมผลก่อนตามเพื่อนบ้าน
- [1.2.46](release-1.2.46.md) — DTAC LLDP Auto ค้น IP จาก Excel และไฟล์สำรอง แล้วเก็บข้อมูลเพื่อนบ้าน AG/CO/AC ต่ออัตโนมัติ
- [1.2.45](release-1.2.45.md) — Windows ใช้บัญชี SAM-BB ที่บันทึกไว้ก่อนบัญชีใน Excel
- [1.2.44](release-1.2.44.md) — นำปุ่มตั้งค่า Gateway ออก และคงหน้าตั้งค่าผู้ใช้ CLLS สำรองทั้ง 5 ช่อง
- [1.2.43](release-1.2.43.md) — ตั้งชื่อผู้ใช้และรหัสผ่าน CLLS สำรองบน Windows ได้ 5 บัญชี
- [1.2.42](release-1.2.42.md) — Auto Add รองรับชื่อไซต์ CPE ที่ขึ้นต้นด้วยตัวอักษร 3 หรือ 4 ตัว เช่น PTTA100 และเพิ่มการตั้งค่าบัญชี Gateway สำรองบน Windows
- [1.2.41](release-1.2.41.md) — ตอบคำถามเปลี่ยนรหัสผ่านของ Huawei และตรวจ prompt ก่อนเก็บข้อมูล
- [1.2.40](release-1.2.40.md) — TRUE Auto-add IP ranges and LLDP rediscovery.
- [1.2.39](release-1.2.39.md): รองรับพอร์ต ZTE xxvgei และ LACP ที่ตัดบรรทัด; Free port และ Live Monitor นับ 25G เป็น 10G และคง 100G ตามข้อมูลจริง

- [1.2.38](https://github.com/kantapon-sam/BotGetLog_Multi/releases/tag/v1.2.38): รวมการแก้ slow authentication ใน 1.2.37 และเพิ่ม TrueLogs ให้ลองบัญชีผู้ใช้ก่อน Control backups ดู [รายละเอียด](../guides/clls-backup-accounts.md)
- 1.2.37 เป็นรุ่นที่ทดสอบบนเซิร์ฟเวอร์ก่อนเพิ่มเงื่อนไข TrueLogs โดยยังไม่ได้ปล่อย Desktop release แยก ผู้ใช้ 1.2.36 อัปเดตเป็น 1.2.38 ได้โดยตรง

## บันทึกเดิม

- [1.2.22](release-1.2.22.txt)
- [1.2.21](release-1.2.21.txt)
- [1.2.20](release-1.2.20.txt)
- [1.2.19](release-1.2.19.txt)
- [1.2.18](release-1.2.18.txt)
- [1.2.17](release-1.2.17.txt)
- [1.2.16](release-1.2.16.txt)
- [1.2.15](release-1.2.15.txt)
- [1.2.14](release-1.2.14.txt)
- [1.2.13](release-1.2.13.txt)
- [1.2.12](release-1.2.12.md)
- [1.2.11](release-1.2.11.md)
- [1.2.8](release-1.2.8.txt)
- [1.2.7](release-1.2.7.txt)
- [1.2.6](release-1.2.6.md)
- [1.2.5](release-1.2.5.md)
- [1.2.4](release-1.2.4.md)
- [1.2.3](release-1.2.3.md)
- [1.2.2](release-1.2.2.md)
- [1.2.1](release-1.2.1.md)
- [1.2.0](release-1.2.0.md)
- [1.1.59](release-1.1.59.md)
- [1.1.58](release-1.1.58.md)
- [1.1.57](release-1.1.57.md)
- [1.1.56](release-1.1.56.md)
- [1.1.55](release-1.1.55.md)
- [1.1.54](release-1.1.54.md)
- [1.1.53](release-1.1.53.md)
- [1.1.52](release-1.1.52.md)
- [1.1.51](release-1.1.51.md)
- [1.1.50](release-1.1.50.md)
- [1.1.49](release-1.1.49.md)
- [1.1.48](release-1.1.48.md)
- [1.1.47](release-1.1.47.md)
- [1.1.46](release-1.1.46.md)
