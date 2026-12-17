# BotGetLog Multi 1.2.50

## DTAC LLDP Auto

ปิด Excel และ CSV ก่อนเริ่ม **LLDP Auto** บอทยังใช้ชื่อจาก `DTAC_Database.csv` ตาม IP เป็นอันดับแรก เมื่อเก็บ log ใหม่ครบและยืนยันชื่อจาก prompt กับ Loopback IP ของ Huawei หรือ ZTE ได้ บอทจะแก้ชื่อในแถวเดิมของ `UserInterface_Input.xlsx` และ `DTAC_Database.csv` พร้อมตั้งชื่อไฟล์ log และปรับรายงานให้ตรงกัน

ดูชื่อก่อนและหลังใน `Name_Updates.csv` ในโฟลเดอร์ของรอบนั้น ไฟล์ที่ต้องแก้จะมีสำเนาก่อนบันทึกใน `_output/System_Log/Input_Backup/` หากชื่อชนกับอุปกรณ์อื่นหรือยืนยันไม่ได้ ให้ตรวจรายการที่บอทแยกไว้

โหมด DTAC ปกติยังทำงานตามเดิม ไฟล์ log เก่าและข้อความดิบใน log จะคงเดิม ดู [วิธีใช้งานและเกณฑ์ตรวจสอบ](../guides/dtac-lldp-auto.md)
