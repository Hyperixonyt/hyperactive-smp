scoreboard objectives add money dummy
scoreboard objectives add gems dummy
scoreboard objectives add time dummy
scoreboard objectives add tmp dummy
scoreboard objectives add side dummy
scoreboard objectives modify side displayname {text:"HyperActive SMP",color:"blue",bold:true}
scoreboard objectives setdisplay sidebar side
scoreboard players set hyper.info side 3
scoreboard players display name hyper.info side "+1 gem per minute"
scoreboard players display numberformat hyper.info side blank
scoreboard objectives add rodused minecraft.used:minecraft.fishing_rod
scoreboard players reset #b side
scoreboard players reset #c side
