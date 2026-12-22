-- using 1569245895 as a seed to the RNG


select s_name,
       s_address
from partsupp
         cross join
     (nation cross join supplier)
         cross join part
where ps_suppkey = supplier.s_suppkey
  and ps_partkey = part.p_partkey
  and p_name like 'chiffon%'
  and s_nationkey = n_nationkey
  and n_name = 'BRAZIL'
group by s_suppkey, s_name, s_address
order by s_name;