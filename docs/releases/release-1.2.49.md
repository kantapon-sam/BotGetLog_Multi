# BotGetLog Multi 1.2.49

## DTAC LLDP Auto

แก้ชื่ออุปกรณ์ใน `DTAC_Database.csv` ข้าง JAR แล้วเริ่ม LLDP Auto รอบใหม่ บอทจะเลือกชื่อจาก CSV ตาม IP สำหรับจุดเริ่มต้นและเพื่อนบ้าน โดยคง IP และเลขแถวใน Excel ไว้ หากข้อมูลไม่ครบหรือจับคู่ได้หลายแบบ บอทจะคงชื่อใน Excel

ถ้าไฟล์ของวันนี้ยังใช้ชื่อเก่าตาม Excel แต่ชื่อที่อุปกรณ์ตอบกลับตรงกับ CSV และคำสั่งครบ บอทจะคัดลอกไฟล์ไปที่ `_output/Total_Log` ด้วยชื่อใหม่ ต้นฉบับยังอยู่ในตำแหน่งเดิม กรณีชื่อที่อุปกรณ์ตอบไม่ตรง ให้ตรวจชื่อและ IP อีกครั้ง

ดู [วิธีเลือกชื่อและใช้ log เดิม](../guides/dtac-lldp-auto.md) โหมด DTAC ปกติยังใช้ชื่อใน Excel

## TRUE Link Optical

This build also includes the optional [ZTE Enable setting](../guides/zte-enable-negotiation.md) for exact primary login targets. It applies only to explicitly listed name and IP pairs.
